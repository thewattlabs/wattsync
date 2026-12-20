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
import nz.mega.sdk.MegaNode as SdkMegaNode
import wattsync.core.mega.MegaGateway
import wattsync.core.mega.MegaNode
import wattsync.core.paths.Paths
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException

/**
 * The one piece of MEGA support that cannot be unit tested here: the translation between the
 * official SDK's callback API and [`MegaGateway`].
 *
 * Everything a sync engine depends on — recursion, scoping, refusals, absent versus unreadable —
 * lives in `MegaBackend` and is measured by `BackendConformance`. This class only moves bytes and
 * awaits callbacks, which is why it is allowed to be a thin, boring adapter rather than a second
 * implementation.
 *
 * Two consequences of the SDK's shape are visible here and are worth knowing:
 * - **Uploads and downloads are file-path based**, so both stage through [cacheDirectory]. A file
 *   the size of the pair's largest member is written twice: once to the cache, once to the service.
 * - **Every request answers on a listener thread**, so each call is bridged to a suspending
 *   `CompletableDeferred`-style await, and the whole adapter runs on [Dispatchers.IO].
 *
 * The second factor is a parameter rather than a prompt: an account with 2FA cannot be logged into
 * without a code, and this class runs inside scheduled work as often as in front of a person. With
 * no code it says so through [MissingCredentialException], which the runner treats as permanent, so
 * a 2FA account reports the missing code once instead of retrying forever.
 *
 * The one SDK shape chosen deliberately: uploads use the name-based `startUpload` overload that the
 * SDK marks deprecated, because the replacement takes a `MegaUploadOptions` whose Java surface this
 * project has never compiled against. Both reach the same transfer, and the deprecated one is the
 * only one whose signature is known here.
 */
class SwigMegaGateway(
    private val cacheDirectory: File,
    private val appKey: String,
    private val email: String,
    private val password: String,
    pin: String? = null,
) : MegaGateway {

    private val pin: String? = pin?.takeIf { it.isNotBlank() }

    private val api by lazy { MegaApiJava(appKey, USER_AGENT, cacheDirectory.absolutePath, null) }

    private val connectMutex = Mutex()

    @Volatile
    private var connected: Boolean = false

    init {
        cacheDirectory.mkdirs()
    }

    override suspend fun connect() {
        connectMutex.withLock {
            if (connected) return
            val code = pin
            try {
                withContext(Dispatchers.IO) {
                    if (code == null) {
                        awaitRequest { listener -> api.login(email, password, listener) }
                    } else {
                        awaitRequest { listener -> api.multiFactorAuthLogin(email, password, code, listener) }
                    }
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

    override suspend fun node(path: String): MegaNode? = withContext(Dispatchers.IO) {
        ensureConnected()
        val normalized = Paths.normalize(path)
        val sdk = resolve(normalized) ?: return@withContext null
        sdk.describe(normalized)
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
            awaitTransfer { listener ->
                api.startDownload(sdk, staged.absolutePath, null, null, true, null, 0, 0, listener)
            }
            staged.readBytes()
        } finally {
            staged.delete()
        }
    }

    @Suppress("DEPRECATION")
    override suspend fun upload(path: String, content: ByteArray): Unit = withContext(Dispatchers.IO) {
        ensureConnected()
        val normalized = Paths.normalize(path)
        val parentPath = Paths.parent(normalized)
        val parent = resolve(parentPath) ?: throw BackendException("missing MEGA folder: $parentPath")
        val name = Paths.name(normalized)
        resolve(normalized)?.let { existing ->
            awaitRequest { listener -> api.remove(existing, listener) }
        }
        val staged = File.createTempFile("mega-upload-", ".part", cacheDirectory)
        try {
            staged.writeBytes(content)
            awaitTransfer { listener ->
                api.startUpload(
                    staged.absolutePath,
                    parent,
                    name,
                    System.currentTimeMillis(),
                    null,
                    false,
                    true,
                    null,
                    listener,
                )
            }
        } finally {
            staged.delete()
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
                awaitRequest { listener -> api.createFolder(segment, parent, listener) }
            }
        }
    }

    override suspend fun remove(path: String): Unit = withContext(Dispatchers.IO) {
        ensureConnected()
        val sdk = resolve(Paths.normalize(path)) ?: return@withContext
        awaitRequest { listener -> api.remove(sdk, listener) }
    }

    override suspend fun move(sourcePath: String, targetPath: String): Unit = withContext(Dispatchers.IO) {
        ensureConnected()
        val source = resolve(Paths.normalize(sourcePath))
            ?: throw NotFoundException("not found: $sourcePath")
        val target = Paths.normalize(targetPath)
        val parentPath = Paths.parent(target)
        val parent = resolve(parentPath) ?: throw BackendException("missing MEGA folder: $parentPath")
        resolve(target)?.let { existing ->
            awaitRequest { listener -> api.remove(existing, listener) }
        }
        awaitRequest { listener -> api.moveNode(source, parent, Paths.name(target), listener) }
    }

    override suspend fun close() {
        if (!connected) return
        runCatching { withContext(Dispatchers.IO) { api.logout() } }
        connected = false
    }

    private suspend fun ensureConnected() {
        if (!connected) connect()
    }

    private fun resolve(normalized: String): SdkMegaNode? {
        val root = api.rootNode ?: throw BackendException("MEGA session is not connected")
        return if (normalized.isEmpty()) root else api.getNodeByPath(normalized, root)
    }

    private fun SdkMegaNode.describe(path: String): MegaNode = MegaNode(
        path = path,
        isDirectory = isFolder,
        sizeBytes = if (isFolder) 0 else size,
        modifiedAtEpochMillis = modificationTime,
    )

    private class MegaRequestFailure(
        val errorCode: Int,
        message: String,
    ) : BackendException(message)

    private suspend fun awaitRequest(start: (MegaRequestListenerInterface) -> Unit): MegaRequest =
        suspendCancellableCoroutine { continuation ->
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
                    if (e.errorCode == MegaError.API_OK) {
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
    }
}
