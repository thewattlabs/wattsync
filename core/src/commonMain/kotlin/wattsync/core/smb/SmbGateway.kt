package wattsync.core.smb

import wattsync.core.spi.BackendException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource

/**
 * One entry of an SMB share, addressed by the path `SmbBackend` speaks.
 *
 * [path] is `/`-separated, relative to the share root and never starts with `/`, matching the
 * [wattsync.core.spi.Backend] contract, so the transport hands its results through without a second path language.
 *
 * [isReparsePoint] is the one field the SPI has no room for: a symlink or a junction is a name that points somewhere
 * else, and an SMB3 server can serve one that points outside the pair's root. It is carried here so the adapter can
 * refuse it by name instead of following it.
 */
data class SmbEntry(
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long?,
    val modifiedAtEpochMillis: Long?,
    val isReparsePoint: Boolean = false,
)

/**
 * The answers an SMB server gives that mean something to a sync engine.
 *
 * A transport that spoke in NTSTATUS would put a Windows constant in `commonMain` and in every test that wants to
 * simulate a sharing violation. The transport therefore translates once, in `SmbjGateway`, and the values here are what
 * the adapter and the fake gateway agree on.
 */
enum class SmbFailureKind {

    /** The object is not there. The SPI's "absent", and the reason a delete is a no-op. */
    OBJECT_NAME_NOT_FOUND,

    /** A component of the path is not there. Also "absent" for the SPI's purposes. */
    OBJECT_PATH_NOT_FOUND,

    /** Listing, reading or deleting as a directory was asked of something that is not one. */
    NOT_A_DIRECTORY,

    /** Reading as a file was asked of a directory. */
    FILE_IS_A_DIRECTORY,

    /** Something of that name already exists, and the request did not ask to replace it. */
    OBJECT_NAME_COLLISION,

    /** The server refused for permission reasons. An answer, never retried. */
    ACCESS_DENIED,

    /** A file is open in another client. An answer, and the one worth phrasing for a person. */
    SHARING_VIOLATION,

    /** The object is being deleted by someone else. Reporting it is the only honest answer. */
    DELETE_PENDING,

    /** A folder that still holds something, deleted without recursion. */
    DIRECTORY_NOT_EMPTY,

    /** The name is not legal on this server: a reserved character, a device name, a trailing dot. */
    OBJECT_NAME_INVALID,

    /** The share or path went away mid-session: transport, worth repeating where repetition is safe. */
    NETWORK_NAME_DELETED,

    /** The session was logged off under us, by the server or by a policy. Transport. */
    USER_SESSION_DELETED,

    /** The socket dropped. Transport. */
    CONNECTION_LOST,

    /** A status this build does not know. Fatal, because guessing is worse than reporting. */
    OTHER,
}

/** A status the server answered with. An answer about the request, never a lost connection. */
class SmbApiException(
    val kind: SmbFailureKind,
    message: String,
    cause: Throwable? = null,
) : BackendException(message, cause)

/**
 * The request was sent and the answer never came back.
 *
 * It exists because the SPI's idempotency gate needs the distinction: this one may have been applied, so a `move` must
 * report it rather than repeat it, while a read may simply be asked again.
 */
class SmbTransportException(message: String, cause: Throwable? = null) : BackendException(message, cause)

/**
 * Nothing was sent: the connection, the logon or the share could not be established.
 *
 * This is the only failure a `move` may be repeated after, because the one thing a failed move cannot survive is
 * arriving twice.
 */
class SmbNotConnectedException(message: String, cause: Throwable? = null) : BackendException(message, cause)

/** One call ran past `SmbConfig.callTimeoutMillis` and was abandoned. Transport: nothing answered. */
class SmbCallTimedOutException(message: String, cause: Throwable? = null) : BackendException(message, cause)

/**
 * The SMB operations [`SmbBackend`] depends on.
 *
 * The split is the same one MEGA uses (`MegaGateway`), for the same reason: everything that can be got wrong about
 * *paths* — recursion, the confined root, staging and parking, refusals, "absent" versus "unreadable" — lives in
 * `SmbBackend`, which is measured by `BackendConformance` against an in-memory gateway. The implementation of this
 * interface is the only part that needs a socket, a server and a real account, and it does nothing but translate.
 *
 * Paths are relative to **the share**, `/`-separated, never leading `/`, and `""` is the share root. The adapter maps
 * its own confined root onto this space, so this interface never learns about the pair's root.
 *
 * Failures are the four types above and nothing else: a server answer is [SmbApiException], a lost answer is
 * [SmbTransportException], a connection that never came up is [SmbNotConnectedException], and a call that ran out of
 * time is [SmbCallTimedOutException]. A failure is never reported as an empty list or a `null`.
 */
interface SmbGateway {

    /** The direct children of the directory at [path]. Throws when it is absent or cannot be listed. */
    suspend fun children(path: String): List<SmbEntry>

    /** The entry at [path], or `null` when there is none. The share root is a directory and always exists. */
    suspend fun stat(path: String): SmbEntry?

    suspend fun read(path: String): ByteArray

    /**
     * [length] bytes of [path] from [offset].
     *
     * SMB2 reads at an offset on an open file, so a sample of a share is one request rather than a download. A server
     * that answers short is telling the truth about a file that ended early, and that is the caller's to interpret; an
     * absent path is [SmbFailureKind.OBJECT_NAME_NOT_FOUND] and a folder is [SmbFailureKind.FILE_IS_A_DIRECTORY], as
     * [read] maps them.
     */
    suspend fun readRange(path: String, offset: Long, length: Int): ByteArray

    /** Creates or truncates the file at [path]. The parent must exist; [SmbBackend] creates it. */
    suspend fun write(path: String, content: ByteArray)

    /**
     * Puts [sourcePath] at [targetPath].
     *
     * With [replaceExisting] a target that is there must be replaced in one request where the server can, and the
     * return value says whether it was: `false` means the server refused to replace it, which is the adapter's cue to
     * park the old copy and move the new one in. Without it, an existing target is [SmbFailureKind.OBJECT_NAME_COLLISION].
     */
    suspend fun rename(sourcePath: String, targetPath: String, replaceExisting: Boolean): Boolean

    /**
     * The file at [path] a buffer at a time, without ever holding it whole.
     *
     * It serves the same bytes as [read], in the same order, and makes the same refusals, but it makes them **at
     * open**: an absent path is [SmbFailureKind.OBJECT_NAME_NOT_FOUND] before a source exists to close, and a folder
     * is [SmbFailureKind.FILE_IS_A_DIRECTORY]. A handle stays open on the share for as long as the source does, so a
     * source that is never closed is a request the server keeps alive.
     */
    suspend fun openSource(path: String): ByteSource

    /**
     * Creates or truncates the file at [path] and serves it a buffer at a time, until the sink is closed.
     *
     * A sink writes the path it is given and nowhere else: staging and the rename that makes a staged file real are
     * [SmbBackend]'s, exactly as they are for [write]. [ByteSink.abort] has to leave nothing behind, which for this
     * transport means closing the handle **and** removing what was written — a share cannot un-write a request.
     */
    suspend fun openSink(path: String): ByteSink

    /** Removes [path]: a file, or a folder with everything below it when [recursive]. Absent is an error here. */
    suspend fun remove(path: String, recursive: Boolean)

    /** Creates one level. An existing directory is [SmbFailureKind.OBJECT_NAME_COLLISION]. */
    suspend fun mkdir(path: String)

    suspend fun close()
}

/**
 * The names an SMB-backed share will not accept, refused before a request is made.
 *
 * Servers differ in what they store: Windows strips a trailing dot or space, refuses the reserved device names and
 * mangles nothing else; Samba on Linux stores most of it and then surprises the next Windows client. The rule here is
 * the intersection that both accept, refused with a message rather than written under a name the user did not choose —
 * a file that arrives as `CON` or `report.` is worse than a run that says why it stopped.
 *
 * The limits are the protocol's, not a server's: 255 UTF-16 code units per component and 32767 for the whole path
 * (MS-SMB2 2.2.13 and the Windows `MAX_PATH` caveat, which is documented in SPECS §13 rather than enforced, because a
 * Samba share with `longpath` enabled is a legitimate target).
 */
object SmbNames {

    /** The characters an SMB name cannot contain, wherever the server runs. */
    private const val ILLEGAL = "\\/:*?\"<>|"

    private val RESERVED = buildSet {
        addAll(listOf("CON", "PRN", "AUX", "NUL"))
        addAll((1..9).flatMap { listOf("COM$it", "LPT$it") })
    }

    const val MAX_SEGMENT_CODE_UNITS = 255
    const val MAX_PATH_CODE_UNITS = 32_767

    /** Throws [wattsync.core.spi.ValidationException] when [path] cannot be addressed on an SMB share. */
    fun validatePath(path: String) {
        val normalized = wattsync.core.paths.Paths.normalize(path)
        if (normalized.length > MAX_PATH_CODE_UNITS) {
            throw wattsync.core.spi.ValidationException(
                "the path is ${normalized.length} characters long, and an SMB share addresses at most " +
                    "$MAX_PATH_CODE_UNITS: $path",
            )
        }
        normalized.split('/').filter { it.isNotEmpty() }.forEach { validateSegment(it) }
    }

    /** Throws [wattsync.core.spi.ValidationException] when one component cannot be a name on an SMB share. */
    fun validateSegment(segment: String) {
        if (segment.isEmpty()) {
            throw wattsync.core.spi.ValidationException("an SMB file name cannot be empty")
        }
        if (segment.length > MAX_SEGMENT_CODE_UNITS) {
            throw wattsync.core.spi.ValidationException(
                "the name ${segment.take(40)}… is ${segment.length} characters long, and an SMB share allows " +
                    "$MAX_SEGMENT_CODE_UNITS",
            )
        }
        val illegal = segment.firstOrNull { it in ILLEGAL || it.code < 0x20 }
        if (illegal != null) {
            val shown = if (illegal.code < 0x20) {
                "U+" + illegal.code.toString(16).uppercase().padStart(4, '0')
            } else {
                illegal.toString()
            }
            throw wattsync.core.spi.ValidationException(
                "the name $segment contains $shown, which an SMB share cannot store; rename it on the folder this " +
                    "pair copies from",
            )
        }
        if (segment.last() == '.' || segment.last() == ' ') {
            throw wattsync.core.spi.ValidationException(
                "the name $segment ends with a dot or a space, which Windows servers silently strip; rename it on the " +
                    "folder this pair copies from",
            )
        }
        val stem = segment.substringBefore('.').uppercase()
        if (stem in RESERVED) {
            throw wattsync.core.spi.ValidationException(
                "$segment is a reserved device name on Windows servers (CON, PRN, AUX, NUL, COM1-9, LPT1-9); " +
                    "rename it on the folder this pair copies from",
            )
        }
    }
}
