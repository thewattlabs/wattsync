package wattsync.core.smb

import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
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
import wattsync.core.spi.PARKED_SUFFIX
import wattsync.core.spi.Streaming

/**
 * What an SMB failure means to the retry policy, in the two shapes the policy needs.
 *
 * The same split SFTP needed, for the same reason and with the same conclusion: there is no status code here, so
 * "the server answered" and "the answer never came" are read off the exception type, and the operations that cannot
 * survive arriving twice use the stricter of the two classifiers.
 *
 * - [repeatable] is for `list`, `metadata`, `read` and `write`: a lost connection says nothing about whether the read
 *   was applied, and a staged write re-creates the same staging file with the same bytes, so asking again is harmless.
 * - [beforeRequest] is for `move` only. It repeats a failure that provably happened before anything was sent
 *   ([SmbNotConnectedException]) and reports everything else, because a rename whose answer was lost has *already*
 *   happened: repeating it would look for a source that is now at the target and fail the run with "not found".
 *
 * `delete` and `createDirectory` use [repeatable], and deliberately: the SPI defines deleting an absent path as a no-op
 * and creating a directory that exists as a name collision the adapter treats as success, so a repeat lands on the same
 * state. WebDAV splits the same way in `WebDavFailures`: a lost acknowledgement is a question every protocol has to
 * answer, and having status codes makes it easier to answer, not a different question.
 */
object SmbFailures {

    /** For an operation a second attempt cannot damage. */
    val repeatable: FailureClassifier = FailureClassifier { failure -> classification(failure) }

    /**
     * For `move`: only a failure that happened before the request left this machine may be repeated.
     *
     * Everything else is [Failure.Fatal], including a dropped connection: a rename whose answer was lost has already
     * happened, and repeating it would look for a source that is now at the target.
     */
    val beforeRequest: FailureClassifier = FailureClassifier { failure ->
        if (failure is SmbNotConnectedException) Failure.Transport(failure) else Failure.Fatal(failure)
    }

    /** The statuses that mean the session or the share went away under the request. */
    private val TRANSPORT_KINDS = setOf(
        SmbFailureKind.NETWORK_NAME_DELETED,
        SmbFailureKind.USER_SESSION_DELETED,
        SmbFailureKind.CONNECTION_LOST,
    )

    private fun classification(failure: Throwable): Failure = when (failure) {
        is SmbCallTimedOutException -> Failure.Transport(failure)
        is SmbTransportException -> Failure.Transport(failure)
        is SmbNotConnectedException -> Failure.Transport(failure)
        is SmbApiException ->
            if (failure.kind in TRANSPORT_KINDS) Failure.Transport(failure) else Failure.Fatal(failure)
        is BackendException -> Failure.Fatal(failure)
        else -> Failure.Fatal(failure)
    }

}

/**
 * An SMB2/SMB3 share as a [Backend], with the three things a sync engine needs before it can rely on the answer: writes
 * that cannot be seen half-finished, retries that only repeat what is safe to repeat, and a deadline that unblocks a
 * wedged server.
 *
 * **Writes are staged.** The content goes to a sibling `<name>.wattsync-tmp-<random>` and is then moved onto the
 * target, because an SMB2 create-with-overwrite truncates in place: a failed write there leaves a half file where the
 * previous version used to be. WebDAV needs none of this — its `PUT` replaces atomically — and that is why SFTP, not
 * WebDAV, is the precedent for this file.
 *
 * **The replacement is repaired, not just attempted.** A rename that replaces is tried first, because every server that
 * can do it does it in one request. Where the server refuses to replace a target that is open, the old copy is parked
 * at `<name>.wattsync-parked`, the new one moved in, and the parked copy deleted only afterwards. A process killed
 * between the park and the move leaves "target absent, parked present", which [repairParked] puts back on the next call:
 * that state is the only one in which the newest version of a file lives under a scratch name.
 *
 * **Confinement is enforced here.** [SmbConfig.rootPath] names a share and a folder inside it; every path the adapter
 * sends is translated into that space, and every path that comes back is translated out of it or refused.
 */
class SmbBackend(
    private val config: SmbConfig,
    private val gateway: SmbGateway,
    private val retry: RetryPolicy = RetryPolicy(
        attempts = 2,
        initialDelay = 400.milliseconds,
        maxDelay = 8.seconds,
    ),
    private val retrySleep: (suspend (Long) -> Unit)? = null,
) : Backend {

    private companion object {
        const val TEMPORARY_INFIX = ".wattsync-tmp-"
    }

    private val folder = config.folder

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val rootResolved = resolve(normalized)
        return repeatable {
            val root = gateway.stat(rootResolved)
                ?: throw NotFoundException("not found: $path")
            if (!root.isDirectory) throw BackendException("not a directory: $path")
            if (root.isReparsePoint) {
                throw BackendException("symlinks and reparse points are not supported: $path")
            }
            val out = mutableListOf<FileEntry>()
            val queue = ArrayDeque<String>()
            queue.addLast(rootResolved)
            val visited = mutableSetOf<String>()
            while (queue.isNotEmpty()) {
                val directory = queue.removeFirst()
                if (!visited.add(directory)) continue
                for (entry in gateway.children(directory)) {
                    if (entry.isReparsePoint) continue
                    out.add(
                        FileEntry(
                            path = relativeTo(entry.path),
                            isDirectory = entry.isDirectory,
                            sizeBytes = if (entry.isDirectory) null else entry.sizeBytes,
                            modifiedAtEpochMillis = entry.modifiedAtEpochMillis,
                            etag = null,
                        ),
                    )
                    if (entry.isDirectory) queue.addLast(entry.path)
                }
            }
            out
        }
    }

    override suspend fun metadata(path: String): FileMetadata {
        val normalized = Paths.normalize(path)
        return repeatable {
            val entry = gateway.stat(resolve(normalized)) ?: throw NotFoundException("not found: $path")
            if (entry.isReparsePoint) {
                throw BackendException("symlinks and reparse points are not supported: $path")
            }
            FileMetadata(
                sizeBytes = if (entry.isDirectory) 0 else entry.sizeBytes ?: 0,
                modifiedAtEpochMillis = entry.modifiedAtEpochMillis,
                etag = null,
                isDirectory = entry.isDirectory,
            )
        }
    }

    override suspend fun read(path: String): ByteArray {
        val normalized = Paths.normalize(path)
        return repeatable {
            val entry = gateway.stat(resolve(normalized)) ?: throw NotFoundException("not found: $path")
            if (entry.isDirectory) throw BackendException("not a file: $path")
            if (entry.isReparsePoint) {
                throw BackendException("symlinks and reparse points are not supported: $path")
            }
            gateway.read(resolve(normalized))
        }
    }

    /**
     * A ranged read, with the same checks [read] makes before it asks for bytes.
     *
     * The stat is not redundant with the gateway's own mapping: a reparse point has to be refused before any bytes are
     * served, which is the rule the whole adapter keeps, and a folder is a different answer from a file that happens to
     * be empty.
     */
    override suspend fun readRange(path: String, offset: Long, length: Int): ByteArray? {
        if (length <= 0) return ByteArray(0)
        val normalized = Paths.normalize(path)
        return repeatable {
            val entry = gateway.stat(resolve(normalized)) ?: throw NotFoundException("not found: $path")
            if (entry.isDirectory) throw BackendException("not a file: $path")
            if (entry.isReparsePoint) {
                throw BackendException("symlinks and reparse points are not supported: $path")
            }
            gateway.readRange(resolve(normalized), offset, length)
        }
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot write the backend root")
        SmbNames.validatePath(normalized)
        val target = resolve(normalized)
        val temporary = target + TEMPORARY_INFIX + randomSuffix()
        try {
            repeatable {
                ensureDirectory(remoteParent(target))
                gateway.write(temporary, content)
                commit(temporary, target)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            discardTemporary(temporary, e)
            throw e
        }
    }

    /**
     * Best-effort removal of what a failed [write] left behind.
     *
     * It runs after the retry loop rather than inside it because the failure that ends the loop is usually the one that
     * killed the connection: cleaning up on the connection that just died is how a `.wattsync-tmp-*` entry survives to
     * be listed as a file of its own on the next scan.
     */
    private suspend fun discardTemporary(temporary: String, failure: Exception) {
        try {
            repeatable { removeIfPresent(temporary) }
        } catch (e: CancellationException) {
            throw e
        } catch (cleanup: Exception) {
            failure.addSuppressed(cleanup)
        }
    }

    /**
     * The share's own file handles, a buffer at a time.
     *
     * The same two refusals [read] makes, made before a handle exists: a folder is not a file, and a reparse point is
     * not followed. [read] and [write] keep their own paths — a staged write is a sequence of requests that the retry
     * policy can repeat and a stream is a handle that cannot be replayed — and the conformance suite asserts that the
     * two agree byte for byte.
     */
    override val streaming: Streaming = object : Streaming {

        override suspend fun openSource(path: String): ByteSource {
            val normalized = Paths.normalize(path)
            return repeatable {
                val entry = gateway.stat(resolve(normalized)) ?: throw NotFoundException("not found: $path")
                if (entry.isDirectory) throw BackendException("not a file: $path")
                if (entry.isReparsePoint) {
                    throw BackendException("symlinks and reparse points are not supported: $path")
                }
                gateway.openSource(resolve(normalized))
            }
        }

        override suspend fun openSink(path: String): ByteSink {
            val normalized = Paths.normalize(path)
            if (normalized.isEmpty()) throw BackendException("cannot write the backend root")
            SmbNames.validatePath(normalized)
            val target = resolve(normalized)
            return repeatable {
                ensureDirectory(remoteParent(target))
                gateway.openSink(target)
            }
        }
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot delete the backend root")
        try {
            repeatable { gateway.remove(resolve(normalized), recursive) }
        } catch (e: NotFoundException) {
            // Deleting an absent path is a no-op: the engines use it to clean up after a failed write.
        }
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val source = Paths.normalize(sourcePath)
        val target = Paths.normalize(targetPath)
        if (source.isEmpty() || target.isEmpty()) throw BackendException("cannot move the backend root")
        if (source == target) return
        SmbNames.validatePath(target)
        beforeRequest {
            val resolvedSource = resolve(source)
            val resolvedTarget = resolve(target)
            if (gateway.stat(resolvedSource) == null) {
                throw NotFoundException("move source not found: $sourcePath")
            }
            ensureDirectory(remoteParent(resolvedTarget))
            commit(resolvedSource, resolvedTarget)
        }
    }

    override suspend fun createDirectory(path: String) {
        val normalized = Paths.normalize(path)
        SmbNames.validatePath(normalized)
        repeatable { ensureDirectory(resolve(normalized)) }
    }

    suspend fun close() {
        gateway.close()
    }

    /**
     * Puts [source] at [target], leaving one file with the new content.
     *
     * Three steps, in the order that loses nothing: a parked copy left by a crash is put back first, because "target
     * absent, parked present" is the state where the only copy is under a scratch name; then one replace-if-exists
     * request, which is what every server that supports it wants; then, for a server that refused, the park-and-move
     * dance. The previous version is never deleted before the new one exists.
     */
    private suspend fun commit(source: String, target: String) {
        repairParked(target)
        if (gateway.stat(target) == null) {
            gateway.rename(source, target, replaceExisting = false)
            return
        }
        if (gateway.rename(source, target, replaceExisting = true)) return
        parkAndMove(source, target)
    }

    private suspend fun parkAndMove(source: String, target: String) {
        val parked = target + PARKED_SUFFIX
        removeIfPresent(parked)
        gateway.rename(target, parked, replaceExisting = false)
        try {
            gateway.rename(source, target, replaceExisting = false)
        } catch (e: Exception) {
            try {
                gateway.rename(parked, target, replaceExisting = false)
            } catch (restoreFailure: Exception) {
                e.addSuppressed(restoreFailure)
            }
            throw e
        }
        try {
            removeIfPresent(parked)
        } catch (e: Exception) {
            // The new file is in place; a leftover parked entry is harmless and the next write repairs it.
        }
    }

    private suspend fun repairParked(target: String) {
        val parked = target + PARKED_SUFFIX
        if (gateway.stat(target) == null && gateway.stat(parked) != null) {
            gateway.rename(parked, target, replaceExisting = false)
        }
    }

    private suspend fun removeIfPresent(resolvedPath: String) {
        try {
            gateway.remove(resolvedPath, recursive = true)
        } catch (e: SmbApiException) {
            if (e.kind != SmbFailureKind.OBJECT_NAME_NOT_FOUND && e.kind != SmbFailureKind.OBJECT_PATH_NOT_FOUND) {
                throw e
            }
        }
    }

    /**
     * Creates every level of [resolvedDirectory] that is missing.
     *
     * Both WebDAV and SFTP create the parents of what they write, because a nested upload that assumed the folder was
     * there would fail on the first new folder of every run. SMB needs it more than either: a write into a missing
     * folder is `STATUS_OBJECT_PATH_NOT_FOUND`, which reads like "absent" and is not.
     */
    private suspend fun ensureDirectory(resolvedDirectory: String) {
        if (resolvedDirectory.isEmpty()) return
        var current = ""
        for (segment in resolvedDirectory.split('/')) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            try {
                gateway.mkdir(current)
            } catch (e: SmbApiException) {
                if (e.kind != SmbFailureKind.OBJECT_NAME_COLLISION) throw e
                val existing = gateway.stat(current)
                if (existing == null || !existing.isDirectory) throw e
            }
        }
    }

    private suspend fun <T> repeatable(block: suspend () -> T): T = guard(SmbFailures.repeatable, block)

    private suspend fun <T> beforeRequest(block: suspend () -> T): T = guard(SmbFailures.beforeRequest, block)

    /**
     * One operation under the retry policy, with the transport's failures turned into the SPI's.
     *
     * The order of the `catch` clauses is the contract: a cancellation is not a failure, an SPI exception the block
     * threw itself (a `NotFoundException` for a missing path) is passed through untouched, and everything the transport
     * reported becomes the failure a caller's `catch (BackendException)` expects.
     */
    private suspend fun <T> guard(classifier: FailureClassifier, block: suspend () -> T): T = try {
        if (retrySleep == null) {
            retrying(policy = retry, classify = classifier) { block() }
        } else {
            retrying(policy = retry, classify = classifier, sleep = retrySleep) { block() }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: SmbApiException) {
        throw translate(e)
    } catch (e: SmbCallTimedOutException) {
        throw BackendException(
            "the SMB call exceeded its ${config.callTimeoutMillis} ms deadline; the server answered nothing",
            e,
        )
    } catch (e: SmbNotConnectedException) {
        throw BackendException(
            "could not connect to the SMB share; check the server, the share name and the credentials: " +
                (e.message ?: e.javaClass.simpleName),
            e,
        )
    } catch (e: SmbTransportException) {
        throw BackendException("the SMB connection dropped: ${e.message ?: e.javaClass.simpleName}", e)
    } catch (e: BackendException) {
        // An SPI exception the operation raised itself — a move whose source is gone, a name the config refused.
        throw e
    } catch (e: Exception) {
        throw BackendException("SMB operation failed: ${e.message ?: e.javaClass.simpleName}", e)
    }

    /**
     * A server answer as the SPI's exception, phrased for the person reading the run history.
     *
     * "not found" is the only one that has a dedicated type, because it is the one the engines act on; the rest are
     * `BackendException`s whose text says what to do about it. It runs after the retry loop, and outside it: nothing
     * here is retryable, or it would have been retried already.
     */
    private fun translate(failure: SmbApiException): BackendException {
        val detail = failure.message ?: "the SMB server refused the request"
        return when (failure.kind) {
            SmbFailureKind.OBJECT_NAME_NOT_FOUND,
            SmbFailureKind.OBJECT_PATH_NOT_FOUND,
            -> NotFoundException(detail, failure)
            SmbFailureKind.NOT_A_DIRECTORY -> BackendException("$detail: not a folder", failure)
            SmbFailureKind.FILE_IS_A_DIRECTORY -> BackendException("$detail: not a file", failure)
            SmbFailureKind.DIRECTORY_NOT_EMPTY ->
                BackendException("$detail: the folder still holds files, so deleting it needs the recursive delete", failure)
            SmbFailureKind.SHARING_VIOLATION ->
                BackendException(
                    "$detail: the file is open in another program, or on another computer using the same share",
                    failure,
                )
            SmbFailureKind.DELETE_PENDING ->
                BackendException("$detail: another client is deleting it; the next run will see the result", failure)
            SmbFailureKind.ACCESS_DENIED ->
                BackendException("$detail: this account is not allowed to do that on this share", failure)
            SmbFailureKind.OBJECT_NAME_COLLISION ->
                BackendException("$detail: something of that name is already there", failure)
            SmbFailureKind.OBJECT_NAME_INVALID ->
                BackendException("$detail: the server will not store that name", failure)
            SmbFailureKind.NETWORK_NAME_DELETED,
            SmbFailureKind.USER_SESSION_DELETED,
            SmbFailureKind.CONNECTION_LOST,
            -> BackendException("$detail: the share went away; the next run will reconnect", failure)
            SmbFailureKind.OTHER -> BackendException(detail, failure)
        }
    }

    private fun resolve(path: String): String {
        val normalized = Paths.normalize(path)
        return when {
            folder.isEmpty() -> normalized
            normalized.isEmpty() -> folder
            else -> "$folder/$normalized"
        }
    }

    private fun relativeTo(resolved: String): String = when {
        resolved == folder -> ""
        folder.isEmpty() -> Paths.normalize(resolved)
        resolved.startsWith("$folder/") -> Paths.normalize(resolved.removePrefix("$folder/"))
        else -> throw BackendException("the server returned a path outside the configured root: $resolved")
    }

    private fun remoteParent(resolved: String): String = resolved.substringBeforeLast('/', "")

    private fun randomSuffix(): String = Random.nextLong().toULong().toString(16).padStart(16, '0')
}
