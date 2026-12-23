package wattsync.core.proton.drive

import wattsync.core.paths.Paths
import wattsync.core.proton.ProtonContentCipher
import wattsync.core.proton.ProtonDriveGateway
import wattsync.core.proton.ProtonDriveNode
import wattsync.core.proton.ProtonExtendedAttributes
import wattsync.core.proton.ProtonKeyException
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonKeyring
import wattsync.core.proton.ProtonNodeIndex
import wattsync.core.proton.ProtonPathResolver
import wattsync.core.spi.BackendException
import wattsync.core.spi.ChangeFeed

/**
 * [ProtonDriveGateway] over our own transport and keyring: the SDK's replacement on the read side.
 *
 * Everything that is not the service itself comes from code that already had tests: the path rules, the absent-versus-
 * empty distinction and the node cache are [ProtonPathResolver]'s and [ProtonNodeIndex]'s, unchanged; the names and keys
 * are [ProtonDriveSource]'s; the bodies are [ProtonDriveTransport]'s. What this class adds is the join and the connection
 * state — so a change here cannot quietly move a path rule.
 *
 * Three shapes of state are deliberate. The signer is a [ProtonKeyHandle], not key material, so nothing here can leak
 * the address key. A connection that fails leaves [connected] `false` and nothing half-open. And the writes refuse with
 * [ProtonDriveError.Unsupported] naming the operation rather than failing later inside a call that looked like it worked:
 * they need the revision, block-upload and trash semantics #117 is about, and a silent no-op would be worse than a
 * refusal.
 *
 * [download] is the read half end to end: the path resolves to a node, the file's own key is unlocked through the key of
 * the folder it sits in, the content-key packet under it unwraps to the revision's session key, the revision's manifest
 * signature is verified over the digests the revision declares, the XAttr decrypts to the file's real size and block
 * layout, and [ProtonDriveContent] then fetches the blocks, checks each against the digest the manifest pinned and
 * decrypts it. The file's key is closed as soon as the download is done, because nothing below a file key descends from
 * it.
 */
class DriveProtonDriveGateway(
    private val transport: ProtonDriveTransport,
    private val keyring: ProtonKeyring,
    private val signer: ProtonKeyHandle,
    private val shareId: String,
    private val rootLinkId: String,
    private val cipher: ProtonContentCipher,
    private val pageSize: Int = ProtonDriveTransport.DEFAULT_PAGE_SIZE,
) : ProtonDriveGateway {

    private var resolver: ProtonPathResolver? = null
    private var events: ChangeFeed? = null
    private var source: ProtonDriveSource? = null
    private val content = ProtonDriveContent(transport, keyring, cipher)

    /** Whether [connect] has completed, which is also what every call below requires. */
    val connected: Boolean get() = resolver != null

    /**
     * The volume's event log, over the same source and the same path index [connect] built.
     *
     * Sharing the index is the whole point: an event carries a link id, and the only thing that can turn one into a path
     * the engines recognise is the index the resolver is filling as it walks. A feed with an index of its own would
     * answer paths nothing else agrees with.
     */
    override val changeFeed: ChangeFeed? get() = events

    override suspend fun connect() {
        val opened = ProtonDriveSource(transport, keyring, signer, shareId, rootLinkId, pageSize)
        val root = opened.open()
        val index = ProtonNodeIndex()
        val paths = ProtonPathResolver(index, opened)
        paths.root(root)
        resolver = paths
        source = opened
        events = ProtonDriveFeed(transport, opened, index, volumeId = opened.volumeId)
    }

    override suspend fun node(path: String): ProtonDriveNode? = resolver().resolve(path)

    override suspend fun children(path: String): List<ProtonDriveNode> = resolver().children(path)

    /**
     * The bytes at [path], decrypted.
     *
     * Every step that can refuse does: an absent path, a folder, a link without file properties, a file with no active
     * revision, a content-key packet this file's key cannot unwrap, a revision whose XAttr does not decrypt under the same
     * key, and (inside [ProtonDriveContent]) a block that does not hash to its digest or does not decrypt under the
     * revision's content key. A file is never handed on with a guess in place of any of them.
     */
    override suspend fun download(path: String): ByteArray {
        val resolver = resolver()
        val source = source ?: throw BackendException("the Proton Drive gateway is not connected")
        val normalized = Paths.normalize(path)
        val node = resolver.resolve(normalized)
            ?: throw ProtonDriveError.NotFound(normalized, "no file at $normalized")
        if (node.isDirectory) {
            throw ProtonDriveError.Malformed("$normalized is a folder, so it has no content to download")
        }
        val parentPath = Paths.parent(normalized)
        val parent = resolver.resolve(parentPath)
            ?: throw ProtonDriveError.NotFound(
                normalized,
                "the folder $parentPath that holds $normalized is not in this tree",
            )

        val link = transport.link(shareId, node.uid)
        val properties = link.fileProperties
            ?: throw ProtonDriveError.Malformed("the link ${link.linkId} carries no file properties")
        val revisionId = properties.activeRevision?.revisionId?.takeIf { it.isNotEmpty() }
            ?: throw ProtonDriveError.Malformed("the file ${link.linkId} has no active revision")

        val nodeKey = source.fileKey(parent.uid, link)
        try {
            val contentKey = keyring.unwrapContentKey(nodeKey, properties.contentKeyPacket)
            val revision = transport.revision(shareId, link.linkId, revisionId)
            requireManifest(revision, link.linkId)
            val expected = attributesOf(revision, nodeKey, link.linkId)
            return content.read(revision, contentKey, expected).plaintext
        } catch (e: ProtonKeyException) {
            throw ProtonDriveError.Malformed(
                "the file ${link.linkId} could not be read as Proton described it: ${e.message}",
                e,
            )
        } finally {
            keyring.close(nodeKey)
        }
    }

    override suspend fun upload(path: String, content: ByteArray) = unsupported("upload", path)

    override suspend fun createFolder(path: String) = unsupported("createFolder", path)

    override suspend fun remove(path: String) = unsupported("remove", path)

    override suspend fun move(sourcePath: String, targetPath: String) =
        unsupported("move", "$sourcePath -> $targetPath")

    override suspend fun close() {
        resolver = null
        events = null
        source = null
    }

    /**
     * Whether the revision's own digests are the ones its manifest signature covers, checked before a block is fetched.
     *
     * The manifest is the root of a download: it is a detached signature by the uploader's address key over the digests
     * the revision declares, so verifying it pins every block's digest before any of them has been transferred, and each
     * block is then checked against the digest that was pinned. It is also the only claim about the file that the service
     * cannot invent on its own, which is why nothing is fetched when it does not verify.
     *
     * Three revisions are refused rather than verified, and each for a reason this endpoint cannot settle: no signature
     * at all, a signature this connection has no key for (a revision uploaded by another member of a shared volume, whose
     * address key `/core/v4/keys?Email=` would resolve), and a revision with a thumbnail, whose digest the v1 body reports
     * in a field of its own with no place in the concatenation the signature covers. Guessing any of them would be
     * reporting a file as verified on the strength of a value this client made up.
     */
    private fun requireManifest(revision: ProtonRevisionDto, linkId: String) {
        if (revision.thumbnail != 0 || revision.thumbnailHash.isNotEmpty()) {
            throw ProtonDriveError.ManifestUnverified(
                revision.revisionId,
                "the revision ${revision.revisionId} of $linkId has a thumbnail, whose digest the manifest also covers " +
                    "in an order this endpoint does not report: the file is refused rather than fetched on a guess about " +
                    "where that digest belongs",
            )
        }
        val signature = revision.manifestSignature.takeIf { it.isNotEmpty() }
            ?: throw ProtonDriveError.ManifestUnverified(
                revision.revisionId,
                "the revision ${revision.revisionId} of $linkId carries no manifest signature, so nothing says who " +
                    "uploaded it and its block digests are only the service's word",
            )
        try {
            keyring.verifyManifest(
                signer = signer,
                digests = revision.blocks.sortedBy { it.index }.map { it.hash },
                signature = signature.encodeToByteArray(),
            )
        } catch (e: ProtonKeyException) {
            throw ProtonDriveError.ManifestUnverified(
                revision.revisionId,
                "the manifest of ${revision.revisionId} in $linkId does not verify: ${e.message}",
            )
        }
    }

    /**
     * A revision's XAttr, decrypted under the file's own key and verified against the address key.
     *
     * This is the only description of a file the service could not have written on its own behalf: the plaintext size and
     * the block layout come from here, and the API's own `ModifyTime` is the upload time rather than the file's.
     */
    private fun attributesOf(
        revision: ProtonRevisionDto,
        nodeKey: ProtonKeyHandle,
        linkId: String,
    ): ProtonExtendedAttributes {
        val encrypted = revision.encryptedXattr?.takeIf { it.isNotEmpty() }
            ?: throw ProtonDriveError.Malformed(
                "the revision ${revision.revisionId} of $linkId carries no extended attributes, so its size and block " +
                    "layout are unknown",
            )
        return keyring.decryptXattr(nodeKey, encrypted.encodeToByteArray(), signer)
    }

    private fun resolver(): ProtonPathResolver =
        resolver ?: throw BackendException("the Proton Drive gateway is not connected")

    private fun unsupported(operation: String, path: String): Nothing =
        throw ProtonDriveError.Unsupported(
            operation,
            "$operation of $path is not implemented yet: it needs the write path's block encryption and its " +
                "revision/trash rules, which is the rest of #117",
        )
}
