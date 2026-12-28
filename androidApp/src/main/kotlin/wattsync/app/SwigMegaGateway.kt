package wattsync.app

import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaError
import nz.mega.sdk.MegaRequest
import nz.mega.sdk.MegaRequestListenerInterface
import nz.mega.sdk.MegaTransfer
import nz.mega.sdk.MegaTransferListenerInterface
import nz.mega.sdk.MegaUploadOptions
import nz.mega.sdk.MegaNode as SdkMegaNode
import wattsync.core.mega.MegaGateway
import wattsync.core.mega.MegaMounts
import wattsync.core.mega.MegaNode
import wattsync.core.mega.MegaPathWalk
import wattsync.core.mega.megaNode
import wattsync.core.paths.Paths
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import java.io.FileInputStream
import java.io.FileOutputStream
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource

/**
 * The one piece of MEGA support that cannot be unit tested here: the translation between the
 * official SDK's callback API and [`MegaGateway`].
 *
 * Everything a sync engine depends on — recursion, scoping, refusals, absent versus unreadable —
 * lives in `MegaBackend` and is measured by `BackendConformance`. This class only moves bytes and
 * awaits callbacks, which is why it is allowed to be a thin, boring adapter rather than a second
 * implementation.
 *
 * What the pinned SDK's documentation decides, and this class therefore does not:
 *
 * - **There is no application key.** `MegaApi` still takes one as its first argument and ignores it,
 *   because `meganz/sdk` stopped sending it (`82fc70961`, "Currently no longer required"; `169adfbf3`,
 *   "Stop using appkey"). MEGA's Java bindings still carry the older claim in a comment, so the
 *   parameter is passed `null`, which is what the current C++ documentation says to do.
 * - **A session is preferred to the password.** `MegaApi::dumpSession` exists so an app can store a
 *   session key instead of the account password — "highly recommended also to enhance the security" —
 *   and the local node cache this class enables "will only be loaded by logging in with a session
 *   key". [connect] therefore logs in with `fastLogin` when a session was saved, falls back to the
 *   password when MEGA has retired it, and hands every session it obtains to [onSession] to store.
 * - **Paths are walked, never parsed.** `MegaApi::getNodeByPath` documents that paths whose names
 *   contain `:` or `\` are not compatible with it, and MEGA allows both in a name, so resolution goes
 *   through [MegaPathWalk] over the same children a listing returns.
 * - **Uploads and downloads are file-path based**, so both stage through [cacheDirectory]. A file the
 *   size of the pair's largest member is written twice: once to the cache, once to the service.
 * - **A transfer names its collision policy.** The staged file exists before a download starts, so
 *   [download] asks MEGA to overwrite it; the documented default renames the finished download to
 *   `name (1)` and leaves the placeholder the caller then reads empty.
 * - **The SDK reports times in seconds** and everything else here is milliseconds: [megaNode] does
 *   that conversion, and an upload keeps the staged file's own mtime rather than inventing one.
 * - **Every request answers on a listener thread**, so each call is bridged to a suspending
 *   `CompletableDeferred`-style await, and the whole adapter runs on [Dispatchers.IO].
 *
 * The second factor is a parameter rather than a prompt: an account with 2FA cannot be logged into
 * without a code, and this class runs inside scheduled work as often as in front of a person. With
 * no code it says so through [MissingCredentialException], which the runner treats as permanent, so
 * a 2FA account reports the missing code once instead of retrying forever.
 */
class SwigMegaGateway(
    private val cacheDirectory: File,
    private val email: String,
    private val password: String?,
    session: String? = null,
    pin: String? = null,
    private val onSession: suspend (String) -> Unit = {},
) : MegaGateway {

    private val pin: String? = pin?.takeIf { it.isNotBlank() }

    private val storedSession: String? = session?.takeIf { it.isNotBlank() }

    private val api by lazy { MegaApiJava(null, USER_AGENT, cacheDirectory.absolutePath, null) }

    private val connectMutex = Mutex()

    @Volatile
    private var connected: Boolean = false

    init {
        cacheDirectory.mkdirs()
    }

    override suspend fun connect() {
        connectMutex.withLock {
            if (connected) return
            try {
                withContext(Dispatchers.IO) {
                    login()
                    awaitRequest { listener -> api.fetchNodes(listener) }
                }
            } catch (failure: MegaRequestFailure) {
                if (failure.errorCode == MegaError.API_EMFAREQUIRED) {
                    throw MissingCredentialException(
                        "This MEGA account uses two-factor authentication. Enter a 2FA code for this run: " +
                            "a scheduled run cannot provide one.",
                    )
                }
                throw failure
            }
            connected = true
        }
    }

    private suspend fun login() {
        if (!resumeStoredSession()) {
            passwordLogin()
        }
        api.dumpSession()?.takeIf { it.isNotBlank() }?.let { session -> onSession(session) }
    }

    private suspend fun resumeStoredSession(): Boolean {
        val session = storedSession ?: return false
        return try {
            awaitRequest { listener -> api.fastLogin(session, listener) }
            true
        } catch (failure: MegaRequestFailure) {
            if (!failure.isRetiredSession) throw failure
            false
        }
    }

    private suspend fun passwordLogin() {
        val secret = password?.takeIf { it.isNotBlank() }
            ?: throw MissingCredentialException(
                "MEGA password is missing for this pair and the saved session is no longer valid; " +
                    "enter the password and run again.",
            )
        val code = pin
        if (code == null) {
            awaitRequest { listener -> api.login(email, secret, listener) }
        } else {
            awaitRequest { listener -> api.multiFactorAuthLogin(email, secret, code, listener) }
        }
    }

    override suspend fun node(path: String): MegaNode? = withContext(Dispatchers.IO) {
        ensureConnected()
        val normalized = Paths.normalize(path)
        val sdk = resolve(normalized) ?: return@withContext null
        sdk.describe(normalized)
    }

    /**
     * The account's `sc` counter, read through the delegate `scripts/build-mega-sdk.sh` adds to the SDK's Java facade.
     *
     * `include/megaapi.h` declares `char *getSequenceNumber()` and `bindings/megaapi.i` marks it `%newobject`, so the
     * SWIG-generated `MegaApi` has it — but `MegaApiJava`, the hand-written facade this adapter drives, does not wrap it
     * at the pinned commit. The build adds that one-line delegate to the staged copy rather than reaching into the
     * facade's internals, and says so there.
     *
     * Read **after** the tree is fetched, never before: `sc` describes the state the SDK has fetched, and a value read
     * from a session that never fetched nodes would be the counter of a tree nobody loaded. A run therefore still pays
     * `fetchNodes` and saves the walk — which is what #122 can honestly claim.
     */
    override suspend fun sequenceNumber(): Long? = withContext(Dispatchers.IO) {
        ensureConnected()
        api.sequenceNumber?.toLongOrNull()
    }

    override suspend fun children(path: String): List<MegaNode> = withContext(Dispatchers.IO) {
        ensureConnected()
        val normalized = Paths.normalize(path)
        val parent = resolve(normalized) ?: return@withContext emptyList()
        if (!parent.isFolder) return@withContext emptyList()
        api.getChildren(parent).map { child ->
            child.describe(if (normalized.isEmpty()) child.name else "$normalized/${child.name}")
        }
    }

    override suspend fun download(path: String): ByteArray = withContext(Dispatchers.IO) {
        ensureConnected()
        val normalized = Paths.normalize(path)
        val sdk = resolve(normalized) ?: throw NotFoundException("not found: $path")
        if (sdk.isFolder) throw BackendException("not a file: $path")
        val staged = File.createTempFile("mega-download-", ".part", cacheDirectory)
        try {
            // The staged file exists, so the placeholder must be replaced: the documented default
            // resolution renames a finished download to "name (1)" and this call would then read the
            // placeholder. "Assume different" also keeps MEGA from fingerprinting the empty file.
            awaitTransfer { listener ->
                api.startDownload(
                    sdk,
                    staged.absolutePath,
                    null,
                    null,
                    false,
                    null,
                    MegaTransfer.COLLISION_CHECK_ASSUMEDIFFERENT,
                    MegaTransfer.COLLISION_RESOLUTION_OVERWRITE,
                    listener,
                )
            }
            staged.readBytes()
        } finally {
            staged.delete()
        }
    }

    override suspend fun upload(path: String, content: ByteArray): Unit = withContext(Dispatchers.IO) {
        val staged = File.createTempFile("mega-upload-", ".part", cacheDirectory)
        try {
            staged.writeBytes(content)
            uploadStaged(path, staged)
        } finally {
            staged.delete()
        }
    }

    /**
     * The file at [path] as a sink the caller fills, over a temporary file on disk.
     *
     * MEGA's SDK uploads a file, not a stream, so the bytes have to land somewhere before the transfer starts. This is
     * that somewhere: the caller's buffers are appended to a temporary file as they arrive, and closing the sink uploads
     * it through the same path [upload] takes. The heap holds one buffer, and what the file costs is temporary space
     * rather than memory — `SPECS` §7 states the trade where a pair on MEGA is described.
     *
     * Abandoning the sink deletes the staged file and touches nothing in the account, which is the same promise every
     * other backend's `abort` makes.
     */
    override suspend fun openSink(path: String): ByteSink = withContext(Dispatchers.IO) {
        ensureConnected()
        val staged = File.createTempFile("mega-sink-", ".part", cacheDirectory)
        object : ByteSink {
            private val output = FileOutputStream(staged)
            private var finished = false

            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                require(!finished) { "the sink for $path is closed" }
                withContext(Dispatchers.IO) { output.write(buffer, offset, length) }
            }

            override suspend fun flush() {
                if (!finished) withContext(Dispatchers.IO) { output.flush() }
            }

            override suspend fun close() {
                if (finished) return
                finished = true
                try {
                    withContext(Dispatchers.IO) { output.close() }
                    uploadStaged(path, staged)
                } finally {
                    staged.delete()
                }
            }

            override suspend fun abort() {
                if (finished) return
                finished = true
                runCatching { output.close() }
                staged.delete()
            }
        }
    }

    /**
     * The file at [path] as a source the caller reads, backed by a download that has already happened.
     *
     * The mirror of [openSink] and for the same reason: the SDK writes a download into a file, so the transfer runs
     * here and the bytes are then served from disk a buffer at a time. A source that opens is a file that exists —
     * an absent path and a folder are refused at open, as `Streaming` promises — and closing it removes the staged copy.
     */
    override suspend fun openSource(path: String): ByteSource = withContext(Dispatchers.IO) {
        ensureConnected()
        val normalized = Paths.normalize(path)
        val sdk = resolve(normalized) ?: throw NotFoundException("not found: $path")
        if (sdk.isFolder) throw BackendException("not a file: $path")
        val staged = File.createTempFile("mega-stream-", ".part", cacheDirectory)
        try {
            awaitTransfer { listener ->
                api.startDownload(
                    sdk,
                    staged.absolutePath,
                    null,
                    null,
                    false,
                    null,
                    MegaTransfer.COLLISION_CHECK_ASSUMEDIFFERENT,
                    MegaTransfer.COLLISION_RESOLUTION_OVERWRITE,
                    listener,
                )
            }
        } catch (e: Throwable) {
            staged.delete()
            throw e
        }
        object : ByteSource {
            private val input = FileInputStream(staged)
            private var finished = false

            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (finished) return 0
                return withContext(Dispatchers.IO) {
                    val read = input.read(buffer, offset, length)
                    if (read < 0) 0 else read
                }
            }

            override suspend fun close() {
                if (finished) return
                finished = true
                runCatching { input.close() }
                staged.delete()
            }
        }
    }

    /**
     * Uploads an already-staged file to [path].
     *
     * The one place an upload is started, so the whole-file write and the streamed one cannot disagree about the
     * replacement rule, the name or the modification time.
     */
    private suspend fun uploadStaged(path: String, staged: File): Unit = withContext(Dispatchers.IO) {
        ensureConnected()
        val normalized = Paths.normalize(path)
        val parentPath = Paths.parent(normalized)
        val parent = resolve(parentPath) ?: throw BackendException("missing MEGA folder: $parentPath")
        val name = Paths.name(normalized)
        resolve(normalized)?.let { existing ->
            awaitRequest(setOf(MegaError.API_ENOENT)) { listener -> api.remove(existing, listener) }
        }
        val options = MegaUploadOptions()
        options.setFileName(name)
        // The staged file is what MEGA sees, so its own mtime is the honest one; inventing a
        // timestamp here is what the previous version got wrong by passing milliseconds.
        options.setMtime(INVALID_CUSTOM_MOD_TIME)
        awaitTransfer { listener ->
            api.startUpload(staged.absolutePath, parent, null, options, listener)
        }
    }

    override suspend fun createFolder(path: String): Unit = withContext(Dispatchers.IO) {
        ensureConnected()
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return@withContext
        var current = ""
        for (segment in normalized.split('/')) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            if (resolve(current) == null) {
                val parentPath = Paths.parent(current)
                val parent = resolve(parentPath)
                    ?: throw BackendException("missing MEGA folder: $parentPath")
                awaitRequest(setOf(MegaError.API_EEXIST)) { listener ->
                    api.createFolder(segment, parent, listener)
                }
            }
        }
    }

    override suspend fun remove(path: String): Unit = withContext(Dispatchers.IO) {
        ensureConnected()
        val sdk = resolve(Paths.normalize(path)) ?: return@withContext
        awaitRequest(setOf(MegaError.API_ENOENT)) { listener -> api.remove(sdk, listener) }
    }

    override suspend fun move(sourcePath: String, targetPath: String): Unit = withContext(Dispatchers.IO) {
        ensureConnected()
        val source = resolve(Paths.normalize(sourcePath))
            ?: throw NotFoundException("not found: $sourcePath")
        val target = Paths.normalize(targetPath)
        val parentPath = Paths.parent(target)
        val parent = resolve(parentPath) ?: throw BackendException("missing MEGA folder: $parentPath")
        resolve(target)?.let { existing ->
            awaitRequest(setOf(MegaError.API_ENOENT)) { listener -> api.remove(existing, listener) }
        }
        awaitRequest { listener -> api.moveNode(source, parent, Paths.name(target), listener) }
    }

    override suspend fun close() {
        if (!connected) return
        // Awaited rather than fired and forgotten: `logout` is what invalidates the session on the
        // server, and a request that never reaches it leaves the account accumulating dead sessions.
        runCatching {
            withContext(Dispatchers.IO) {
                awaitRequest(setOf(MegaError.API_ESID)) { listener -> api.logout(listener) }
            }
        }
        connected = false
    }

    private suspend fun ensureConnected() {
        if (!connected) connect()
    }

    /**
     * Resolves the account's own tree the way [MegaPathWalk] always has, and resolves the reserved
     * `in-shares/<owner>/<folder>` prefix through the shared folder's root.
     *
     * `MegaApi::getInShares` hands over those roots with their keys already unwrapped, and
     * `MegaApi::getUserFromInShare` names the account sharing each one — which is what makes the
     * prefix addressable without the SDK's own `email:path` form, a syntax that only exists for
     * `getNodeByPath` and that this adapter does not use.
     */
    private fun resolve(normalized: String): SdkMegaNode? {
        val mounted = MegaMounts.parse(normalized)
        if (mounted != null) {
            val root = sharedRoots()
                .firstOrNull { it.owner == mounted.owner && it.node.name == mounted.name }
                ?: return null
            return walk(mounted.rest, root.node)
        }
        return walk(normalized, api.rootNode ?: throw BackendException("MEGA session is not connected"))
    }

    private fun walk(path: String, root: SdkMegaNode): SdkMegaNode? = MegaPathWalk.resolve(
        path,
        root = { root },
        children = { node -> api.getChildren(node) },
        name = { node -> node.name },
        isDirectory = { node -> node.isFolder },
    )

    private class SharedRoot(val owner: String, val node: SdkMegaNode)

    private fun sharedRoots(): List<SharedRoot> = api.getInShares().orEmpty().mapNotNull { node ->
        val owner = api.getUserFromInShare(node)?.email?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        SharedRoot(owner, node)
    }

    override suspend fun fingerprint(path: String): String? = withContext(Dispatchers.IO) {
        val node = resolve(Paths.normalize(path)) ?: return@withContext null
        if (node.isFolder) null else node.fingerprint?.takeIf { it.isNotBlank() }
    }

    private fun SdkMegaNode.describe(path: String): MegaNode =
        megaNode(path, isFolder, size, modificationTime)

    private class MegaRequestFailure(
        val errorCode: Int,
        message: String,
    ) : BackendException(message) {

        /** MEGA retires sessions server-side; its documentation's answer is a fresh login. */
        val isRetiredSession: Boolean
            get() = errorCode == MegaError.API_ESID || errorCode == MegaError.API_EKEY
    }

    private suspend fun awaitRequest(
        ignoreErrors: Set<Int> = emptySet(),
        start: (MegaRequestListenerInterface) -> Unit,
    ): MegaRequest = suspendCancellableCoroutine { continuation ->
        start(object : MegaRequestListenerInterface {
            override fun onRequestStart(api: MegaApiJava, request: MegaRequest) = Unit

            override fun onRequestUpdate(api: MegaApiJava, request: MegaRequest) = Unit

            override fun onRequestTemporaryError(
                api: MegaApiJava,
                request: MegaRequest,
                e: MegaError,
            ) = Unit

            override fun onRequestFinish(api: MegaApiJava, request: MegaRequest, e: MegaError) {
                if (!continuation.isActive) return
                if (e.errorCode == MegaError.API_OK || ignoreErrors.contains(e.errorCode)) {
                    continuation.resume(request)
                } else {
                    continuation.resumeWithException(
                        MegaRequestFailure(e.errorCode, "MEGA request failed: ${e.errorString ?: e.errorCode}"),
                    )
                }
            }
        })
    }

    private suspend fun awaitTransfer(start: (MegaTransferListenerInterface) -> Unit): MegaTransfer =
        suspendCancellableCoroutine { continuation ->
            start(object : MegaTransferListenerInterface {
                override fun onTransferStart(api: MegaApiJava, transfer: MegaTransfer) = Unit

                override fun onTransferUpdate(api: MegaApiJava, transfer: MegaTransfer) = Unit

                override fun onTransferTemporaryError(
                    api: MegaApiJava,
                    transfer: MegaTransfer,
                    e: MegaError,
                ) = Unit

                override fun onTransferData(
                    api: MegaApiJava,
                    transfer: MegaTransfer,
                    buffer: ByteArray,
                ): Boolean = false

                override fun onFolderTransferUpdate(
                    api: MegaApiJava,
                    transfer: MegaTransfer,
                    stage: Int,
                    folderCount: Long,
                    createdFolderCount: Long,
                    fileCount: Long,
                    currentFolder: String?,
                    currentFileLeafName: String?,
                ) = Unit

                override fun onTransferFinish(
                    api: MegaApiJava,
                    transfer: MegaTransfer,
                    e: MegaError,
                ) {
                    if (!continuation.isActive) return
                    if (e.errorCode == MegaError.API_OK) {
                        continuation.resume(transfer)
                    } else {
                        continuation.resumeWithException(
                            BackendException("MEGA transfer failed: ${e.errorString ?: e.errorCode}"),
                        )
                    }
                }
            })
        }

    private companion object {
        const val USER_AGENT = "Wattsync-Android"

        /** `MegaUploadOptions::INVALID_CUSTOM_MOD_TIME`, which the Java bindings do not expose. */
        const val INVALID_CUSTOM_MOD_TIME = -1L
    }
}
