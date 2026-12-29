package wattsync.core.proton.drive

import kotlin.time.Clock
import kotlin.time.Instant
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
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.ChangeFeed

/**
 * [ProtonDriveGateway] over our own transport and keyring: the SDK's replacement, on both halves.
 *
 * Everything that is not the service itself comes from code that already had tests: the path rules, the absent-versus-
 * empty distinction and the node cache are [ProtonPathResolver]'s and [ProtonNodeIndex]'s, unchanged; the names and keys
 * are [ProtonDriveSource]'s; the bodies are [ProtonDriveTransport]'s; a revision's blocks are [ProtonDriveContent]'s to
 * read and [ProtonDriveUpload]'s to write. What this class adds is the join and the connection state — so a change here
 * cannot quietly move a path rule.
 *
 * Two shapes of state are deliberate. The signer is a [ProtonKeyHandle], not key material, so nothing here can leak the
 * address key. And a connection that fails leaves [connected] `false` and nothing half-open.
 *
 * The write half keeps the three rules #109 settled, and each one is visible in where the work happens rather than in a
 * comment about it. [upload] gives an existing file a **new revision** rather than a second link at the same name, and
 * what it writes is [ProtonDriveUpload]'s, so the digests, the manifest and the attributes an upload commits are the ones
 * a download will check. [move] trashes whatever already holds the name it is moving onto, because Proton's move renames
 * into a folder rather than replacing what is named there, and re-encrypts the moved node's name and passphrase because
 * both are sealed to the folder that holds it. And every write records its outcome in the path index only after the
 * service has answered — a draft revision is not a file, a create that failed is not a node, and a link the service
 * answered `2501` about is still where it was.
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
    private val signatureAddress: String,
    private val linkBatchSize: Int = ProtonDriveTransport.DEFAULT_LINK_BATCH,
    private val now: () -> Instant = { Clock.System.now() },
) : ProtonDriveGateway {

    private var resolver: ProtonPathResolver? = null
    private var events: ChangeFeed? = null
    private var source: ProtonDriveSource? = null
    private val content = ProtonDriveContent(transport, keyring, cipher)
    private val upload = ProtonDriveUpload(transport, keyring, cipher)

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
        val opened = ProtonDriveSource(transport, keyring, signer, shareId, rootLinkId, linkBatchSize)
        val root = opened.open()
        val index = ProtonNodeIndex()
        val paths = ProtonPathResolver(index, opened)
        paths.root(root)
        resolver = paths
        source = opened
        events = ProtonDriveFeed(
            transport,
            opened,
            index,
            volumeId = opened.volumeId,
            onStaleTree = { paths.root(rootLinkId) },
        )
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
    /**
     * The same file as [download], handed over a block at a time.
     *
     * Everything a download decides before it fetches a block is decided here in the same order — the node, the active
     * revision, the manifest signature, the attributes — and then the blocks are fetched, checked and decrypted as the
     * caller reads them, so nothing holds the file.
     */
    override suspend fun openSource(path: String): ByteSource {
        val resolver = resolver()
        val source = source ?: throw BackendException("the Proton Drive gateway is not connected")
        val normalized = Paths.normalize(path)
        val node = resolver.resolve(normalized)
            ?: throw ProtonDriveError.NotFound(normalized, "no file at $normalized")
        if (node.isDirectory) {
            throw ProtonDriveError.Malformed("$normalized is a folder, so it has no content to stream")
        }
        val parentPath = Paths.parent(normalized)
        val parent = resolver.resolve(parentPath)
            ?: throw ProtonDriveError.NotFound(
                normalized,
                "the folder $parentPath that holds $normalized is not in this tree",
            )

        val link = transport.link(source.volumeId, node.uid)
        val properties = link.fileProperties
            ?: throw ProtonDriveError.Malformed("the link ${link.linkId} carries no file properties")
        val revisionId = properties.activeRevision?.revisionId?.takeIf { it.isNotEmpty() }
            ?: throw ProtonDriveError.Malformed("the file ${link.linkId} has no active revision")

        val nodeKey = source.fileKey(parent.uid, link)
        val contentKey = keyring.unwrapContentKey(nodeKey, properties.contentKeyPacket)
        val revision = transport.revision(source.volumeId, link.linkId, revisionId)
        requireManifest(revision, link.linkId)
        val expected = attributesOf(revision, nodeKey, link.linkId)
        return content.openStream(revision, contentKey, expected)
    }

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

        val link = transport.link(source.volumeId, node.uid)
        val properties = link.fileProperties
            ?: throw ProtonDriveError.Malformed("the link ${link.linkId} carries no file properties")
        val revisionId = properties.activeRevision?.revisionId?.takeIf { it.isNotEmpty() }
            ?: throw ProtonDriveError.Malformed("the file ${link.linkId} has no active revision")

        val nodeKey = source.fileKey(parent.uid, link)
        try {
            val contentKey = keyring.unwrapContentKey(nodeKey, properties.contentKeyPacket)
            val revision = transport.revision(source.volumeId, link.linkId, revisionId)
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

    /**
     * The bytes at [path], written as a file the account can read back.
     *
     * Two shapes, and which one is taken is decided by what the path already holds rather than by the caller: an absent
     * path is a file created under its folder, and an existing one is a new **revision** of that file — the same link,
     * the same node key, the same content key — because two links with one name is a tree where every later lookup
     * answers with whichever the service lists first. The path index is told only after the service has committed the
     * revision, so a failed upload leaves this run believing the file still says what it said.
     *
     * The parent is the caller's to create — the backend's `write` makes each missing level — because a gateway that
     * created folders on the way to a file would be making decisions about the tree that belong to the path rules.
     */
    /**
     * The current revision's digest set, joined in index order, after its manifest signature has been verified.
     *
     * Nothing is downloaded: a revision answers its block digests, and the signature over them is what makes the set
     * worth recording. A revision this client cannot verify throws — the three cases are the ones the download path
     * already refuses — because answering with digests nobody had vouched for would be a witness over an unverified
     * claim.
     */
    override suspend fun contentDigest(path: String): String? {
        val resolver = resolver()
        val source = requireSource()
        val normalized = Paths.normalize(path)
        val node = resolver.resolve(normalized) ?: return null
        if (node.isDirectory) return null
        val link = transport.link(source.volumeId, node.uid)
        val properties = link.fileProperties ?: return null
        val revisionId = properties.activeRevision?.revisionId?.takeIf { it.isNotEmpty() } ?: return null
        val revision = transport.revision(source.volumeId, link.linkId, revisionId)
        requireManifest(revision, link.linkId)
        return revision.blocks.sortedBy { it.index }.joinToString(",") { it.hash }
    }

    override suspend fun upload(path: String, content: ByteArray) {
        val resolver = resolver()
        val source = requireSource()
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) {
            throw ProtonDriveError.Malformed("the root of the share is a folder, so it has no content to write")
        }
        val parentPath = Paths.parent(normalized)
        val parent = resolver.resolve(parentPath)
            ?: throw ProtonDriveError.NotFound(
                parentPath,
                "the folder $parentPath that would hold $normalized is absent",
            )
        if (!parent.isDirectory) {
            throw ProtonDriveError.Malformed("$parentPath is a file, so nothing can be written under it")
        }
        val name = normalized.substringAfterLast('/')
        val existing = resolver.resolve(normalized)
        if (existing?.isDirectory == true) {
            throw ProtonDriveError.Malformed("$normalized is a folder, so a file cannot be written over it")
        }

        val linkId = try {
            if (existing == null) create(source, parent, name, content) else revise(source, parent, existing, content)
        } catch (e: ProtonKeyException) {
            throw ProtonDriveError.Malformed(
                "$normalized could not be written as Proton described it: ${e.message}",
                e,
            )
        }
        resolver.recordCreated(
            ProtonDriveNode(
                path = normalized,
                isDirectory = false,
                sizeBytes = content.size.toLong(),
                modifiedAtEpochMillis = null,
                uid = linkId,
            ),
        )
    }

    /**
     * A folder at [path], created under the folder that holds it.
     *
     * A path that already holds a folder is answered rather than refused: creating a directory is what a caller asks
     * for, and the tree already looks like that. A path that holds a file is refused, because the alternative is a file
     * and a folder with one name.
     *
     * The created folder's key is kept by the source once the service has answered its link id — a folder this run made
     * is in no listing yet, and a write below it needs its key to hash a name and to make a child — which is the same
     * handle a listed folder's key is, held for the run.
     */
    override suspend fun createFolder(path: String) {
        val resolver = resolver()
        val source = requireSource()
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return
        val parentPath = Paths.parent(normalized)
        val parent = resolver.resolve(parentPath)
            ?: throw ProtonDriveError.NotFound(
                parentPath,
                "the folder $parentPath that would hold $normalized is absent",
            )
        if (!parent.isDirectory) {
            throw ProtonDriveError.Malformed("$parentPath is a file, so nothing can be created under it")
        }
        val name = normalized.substringAfterLast('/')
        val existing = resolver.resolve(normalized)
        if (existing != null) {
            if (existing.isDirectory) return
            throw ProtonDriveError.Malformed("$normalized is a file, so a folder cannot be created at its name")
        }

        val created = try {
            source.newFolder(parent.uid, name)
        } catch (e: ProtonKeyException) {
            throw ProtonDriveError.Malformed(
                "$normalized could not be created as Proton described it: ${e.message}",
                e,
            )
        }
        val linkId = transport.createFolder(
            source.volumeId,
            ProtonCreateFolderDto(
                parentLinkId = parent.uid,
                encryptedName = created.identity.encryptedName,
                nameHash = source.nameHash(parent.uid, name),
                nodeKey = created.identity.nodeKey,
                nodeHashKey = created.hashKey,
                nodePassphrase = created.identity.nodePassphrase,
                nodePassphraseSignature = created.identity.nodePassphraseSignature,
                signatureAddress = signatureAddress,
            ),
        )
        if (linkId.isEmpty()) {
            throw ProtonDriveError.Malformed(
                "the service answered no link id for the folder $normalized, so nothing here knows what to record",
            )
        }
        source.rememberFolder(parent.uid, linkId, created)
        resolver.recordCreated(
            ProtonDriveNode(
                path = normalized,
                isDirectory = true,
                sizeBytes = 0,
                modifiedAtEpochMillis = null,
                uid = linkId,
            ),
        )
    }

    /**
     * [path] and everything below it, moved to the trash.
     *
     * Trash rather than delete, because that is what Proton's removal is and what a sync run needs: a folder moved as a
     * unit (`trash_multiple` trashes a subtree in one request) and recoverable by the user, which is what makes a wrong
     * deletion recoverable rather than final.
     *
     * The per-link answer is read as the answer. The service replies `200` and then says, link by link, whether it acted
     * — so a code that is not one of Proton's successes is a [ProtonDriveError.LinkRefused] and the path index keeps the
     * node. An absent path is a refusal too, rather than a silent success: `ProtonDriveBackend.delete` already returns
     * early for one, so reaching here with a path the tree does not have means the tree changed under this run.
     */
    override suspend fun remove(path: String) {
        val resolver = resolver()
        val source = requireSource()
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) {
            throw ProtonDriveError.Malformed("the root of the share cannot be removed: it is where everything else hangs")
        }
        val node = resolver.resolve(normalized)
            ?: throw ProtonDriveError.NotFound(normalized, "no node at $normalized, so there is nothing to remove")
        trash(source, node.uid, normalized)
        resolver.recordRemoved(normalized)
    }

    /**
     * [sourcePath] to [targetPath], under the name the new folder will read.
     *
     * Two things happen before the move itself and both are rules rather than choices.
     *
     * A move renames into a folder rather than replacing what is named there — Proton answers `2500` and the path
     * language cannot express two nodes of one name — so whatever already sits at [targetPath] is trashed *first*, which
     * is what #109 settled as trash-before-move. The order has a cost worth naming: a move that fails after the trash
     * leaves the destination empty, and the alternative is a tree that cannot be read.
     *
     * And the node is re-encrypted before the request, because a name is encrypted to the folder that holds it and so is
     * the passphrase its key is locked with: [ProtonKeyring.moveNode] opens the passphrase with the folder the node is
     * leaving and seals it to the folder it is entering, which is the one step of a move that involves a secret. What the
     * request carries beyond those two is the name hash under the *new* folder's hash key and the hash the node has now,
     * which is how the service refuses a move that would race a rename.
     *
     * Nothing is recorded before the service answers, so a refused move leaves the index on the tree the service has.
     */
    override suspend fun move(sourcePath: String, targetPath: String) {
        val resolver = resolver()
        val source = requireSource()
        val from = Paths.normalize(sourcePath)
        val to = Paths.normalize(targetPath)
        if (from.isEmpty() || to.isEmpty()) {
            throw ProtonDriveError.Malformed("the root of the share cannot be moved: it is where everything else hangs")
        }
        if (from == to) return
        if (to.startsWith("$from/")) {
            throw ProtonDriveError.Malformed("$from cannot be moved into itself, at $to")
        }
        val node = resolver.resolve(from)
            ?: throw ProtonDriveError.NotFound(from, "no node at $from, so there is nothing to move")
        val oldParent = resolver.resolve(Paths.parent(from))
            ?: throw ProtonDriveError.NotFound(Paths.parent(from), "the folder $from sits in is absent")
        val newParentPath = Paths.parent(to)
        val newParent = resolver.resolve(newParentPath)
            ?: throw ProtonDriveError.NotFound(
                newParentPath,
                "the folder $newParentPath that would hold $to is absent",
            )
        if (!newParent.isDirectory) {
            throw ProtonDriveError.Malformed("$newParentPath is a file, so nothing can be moved under it")
        }

        val occupant = resolver.resolve(to)
        if (occupant != null) {
            trash(source, occupant.uid, to)
            resolver.recordRemoved(to)
        }

        val name = to.substringAfterLast('/')
        val link = transport.link(source.volumeId, node.uid)
        val moved = try {
            keyring.moveNode(
                oldParent = source.folderKey(oldParent.uid),
                newParent = source.folderKey(newParent.uid),
                signer = signer,
                encryptedPassphrase = link.nodePassphrase.encodeToByteArray(),
                passphraseSignature = link.nodePassphraseSignature.encodeToByteArray(),
                name = name,
            )
        } catch (e: ProtonKeyException) {
            throw ProtonDriveError.Malformed(
                "$from could not be re-encrypted for $newParentPath: ${e.message}",
                e,
            )
        }
        transport.moveLink(
            source.volumeId,
            node.uid,
            ProtonMoveLinkDto(
                parentLinkId = newParent.uid,
                encryptedName = moved.encryptedName,
                nodePassphrase = moved.nodePassphrase,
                nameHash = source.nameHash(newParent.uid, name),
                originalHash = link.nameHash,
                nameSignatureEmail = signatureAddress,
            ),
        )
        resolver.recordMoved(from, node.copy(path = to))
    }

    /**
     * One link's trip to the trash, with its per-link answer read as an answer.
     *
     * The service names every link it was asked about, so a link missing from the `Responses` array is a body this client
     * cannot read rather than a link that was removed: nothing is recorded from an answer that does not mention the node.
     */
    private suspend fun trash(source: ProtonDriveSource, uid: String, path: String) {
        val answered = transport.trash(source.volumeId, listOf(uid))
        val answer = answered.firstOrNull { it.linkId == uid }
            ?: throw ProtonDriveError.Malformed(
                "the service answered about ${answered.size} links and none of them is $uid, so whether $path was " +
                    "trashed is unknown",
            )
        val code = answer.response.code
        if (!ProtonDriveTransport.isOkCode(code)) {
            throw ProtonDriveError.LinkRefused(
                uid,
                code,
                "the service refused to trash $path: code $code" +
                    answer.response.error.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty(),
            )
        }
    }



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

    /**
     * The file at [path], written a buffer at a time.
     *
     * A file that is there gets a new revision and a file that is not gets a link, which is the same rule the whole-file
     * write follows; the difference is that the draft is handed back as a sink, so the caller's bytes go straight into
     * blocks instead of into an array that holds the file. The node key opened for the draft is released by the sink when
     * it commits or is abandoned, so it is not held beyond the write.
     */
    override suspend fun openSink(path: String): ByteSink {
        val resolver = resolver()
        val source = source ?: throw BackendException("the Proton Drive gateway is not connected")
        val normalized = Paths.normalize(path)
        val parentPath = Paths.parent(normalized)
        val parent = resolver.resolve(parentPath)
            ?: throw ProtonDriveError.NotFound(
                normalized,
                "the folder $parentPath that holds $normalized is not in this tree",
            )
        val existing = resolver.resolve(normalized)
        if (existing != null && existing.isDirectory) {
            throw ProtonDriveError.Malformed("$normalized is a folder, so it has no content to write")
        }
        val name = normalized.substringAfterLast('/')

        var opened: ProtonKeyHandle? = null
        val revision = try {
            if (existing == null) {
                val created = source.newFile(parent.uid, name)
                val nodeKey = source.newNodeKey(parent.uid, created.identity)
                opened = nodeKey
                val answer = transport.createFileDraft(
                    source.volumeId,
                    ProtonCreateFileDraftDto(
                        parentLinkId = parent.uid,
                        encryptedName = created.identity.encryptedName,
                        nameHash = source.nameHash(parent.uid, name),
                        mimeType = DEFAULT_MIME_TYPE,
                        contentKeyPacket = created.contentKeyPacket,
                        contentKeyPacketSignature = created.contentKeyPacketSignature,
                        nodeKey = created.identity.nodeKey,
                        nodePassphrase = created.identity.nodePassphrase,
                        nodePassphraseSignature = created.identity.nodePassphraseSignature,
                        signatureAddress = signatureAddress,
                    ),
                )
                if (answer.linkId.isEmpty() || answer.revisionId.isEmpty()) {
                    throw ProtonDriveError.Malformed(
                        "the service answered no link and revision for the new file $name under ${parent.uid}",
                    )
                }
                ProtonUploadRevision(
                    shareId = shareId,
                    volumeId = source.volumeId,
                    addressId = source.addressId,
                    linkId = answer.linkId,
                    revisionId = answer.revisionId,
                    contentKey = created.contentKey,
                    nodeKey = nodeKey,
                    contentKeyPacket = created.contentKeyPacket,
                    isNew = true,
                )
            } else {
                val link = transport.link(source.volumeId, existing.uid)
                val properties = link.fileProperties
                    ?: throw ProtonDriveError.Malformed("the link ${link.linkId} carries no file properties")
                val current = properties.activeRevision?.revisionId?.takeIf { it.isNotEmpty() }
                    ?: throw ProtonDriveError.Malformed(
                        "the file ${link.linkId} has no active revision, so there is no version for a new one to " +
                            "supersede",
                    )
                val nodeKey = source.fileKey(parent.uid, link)
                opened = nodeKey
                val contentKey = keyring.unwrapContentKey(nodeKey, properties.contentKeyPacket)
                val revisionId = transport.createRevisionDraft(
                    source.volumeId,
                    link.linkId,
                    ProtonCreateRevisionDraftDto(currentRevisionId = current),
                )
                if (revisionId.isEmpty()) {
                    throw ProtonDriveError.Malformed(
                        "the service answered no revision id for the new version of ${link.linkId}",
                    )
                }
                ProtonUploadRevision(
                    shareId = shareId,
                    volumeId = source.volumeId,
                    addressId = source.addressId,
                    linkId = link.linkId,
                    revisionId = revisionId,
                    contentKey = contentKey,
                    nodeKey = nodeKey,
                    contentKeyPacket = properties.contentKeyPacket,
                    isNew = false,
                )
            }
        } catch (e: Throwable) {
            opened?.let { keyring.close(it) }
            throw e
        }

        val held = opened
            ?: throw ProtonDriveError.Malformed("the draft for $normalized opened no node key to seal its attributes")
        return upload.openSink(
            revision = revision,
            signer = signer,
            signatureAddress = signatureAddress,
            modificationTime = modificationTime(),
            onFinished = { keyring.close(held) },
            onCommitted = { linkId, size ->
                resolver.recordCreated(
                    ProtonDriveNode(
                        path = normalized,
                        isDirectory = false,
                        sizeBytes = size,
                        modifiedAtEpochMillis = null,
                        uid = linkId,
                    ),
                )
            },
        )
    }

    /**
     * A file created under [parent]: its identity, its content key, and the revision the service opens for its blocks.
     *
     * The node key this file was made with is unlocked again through its parent for the length of the write, because the
     * attributes are sealed to it. That also means the write uses the key the request sent — opened through the same
     * passphrase signature a download would check — rather than one this code happened to still hold.
     */
    private suspend fun create(
        source: ProtonDriveSource,
        parent: ProtonDriveNode,
        name: String,
        content: ByteArray,
    ): String {
        val created = source.newFile(parent.uid, name)
        val nodeKey = source.newNodeKey(parent.uid, created.identity)
        try {
            val answer = transport.createFileDraft(
                source.volumeId,
                ProtonCreateFileDraftDto(
                    parentLinkId = parent.uid,
                    encryptedName = created.identity.encryptedName,
                    nameHash = source.nameHash(parent.uid, name),
                    mimeType = DEFAULT_MIME_TYPE,
                    contentKeyPacket = created.contentKeyPacket,
                    contentKeyPacketSignature = created.contentKeyPacketSignature,
                    nodeKey = created.identity.nodeKey,
                    nodePassphrase = created.identity.nodePassphrase,
                    nodePassphraseSignature = created.identity.nodePassphraseSignature,
                    signatureAddress = signatureAddress,
                ),
            )
            if (answer.linkId.isEmpty() || answer.revisionId.isEmpty()) {
                throw ProtonDriveError.Malformed(
                    "the service answered no link and revision for the new file $name under ${parent.uid}, so its " +
                        "blocks have nowhere to go",
                )
            }
            upload.write(
                revision = ProtonUploadRevision(
                    shareId = shareId,
                    volumeId = source.volumeId,
                    addressId = source.addressId,
                    linkId = answer.linkId,
                    revisionId = answer.revisionId,
                    contentKey = created.contentKey,
                    nodeKey = nodeKey,
                    contentKeyPacket = created.contentKeyPacket,
                    isNew = true,
                ),
                signer = signer,
                signatureAddress = signatureAddress,
                plaintext = content,
                modificationTime = modificationTime(),
            )
            return answer.linkId
        } finally {
            keyring.close(nodeKey)
        }
    }

    /**
     * A new revision of the file at [node], which is what an update is.
     *
     * The file's own key and its existing content key are used as they are: Proton gives a new revision the *same*
     * session key the previous one was encrypted with, so a revision that made a new one would leave the file's earlier
     * versions unreadable. The current revision is named in the draft request, which is what makes the update atomic —
     * the service answers `409` rather than letting two clients build on one revision.
     */
    private suspend fun revise(
        source: ProtonDriveSource,
        parent: ProtonDriveNode,
        node: ProtonDriveNode,
        content: ByteArray,
    ): String {
        val link = transport.link(source.volumeId, node.uid)
        val properties = link.fileProperties
            ?: throw ProtonDriveError.Malformed("the link ${link.linkId} carries no file properties")
        val current = properties.activeRevision?.revisionId?.takeIf { it.isNotEmpty() }
            ?: throw ProtonDriveError.Malformed(
                "the file ${link.linkId} has no active revision, so there is no version for a new one to supersede",
            )
        val nodeKey = source.fileKey(parent.uid, link)
        try {
            val contentKey = keyring.unwrapContentKey(nodeKey, properties.contentKeyPacket)
            val revisionId = transport.createRevisionDraft(
                source.volumeId,
                link.linkId,
                ProtonCreateRevisionDraftDto(currentRevisionId = current),
            )
            if (revisionId.isEmpty()) {
                throw ProtonDriveError.Malformed(
                    "the service answered no revision id for the new version of ${link.linkId}",
                )
            }
            upload.write(
                revision = ProtonUploadRevision(
                    shareId = shareId,
                    volumeId = source.volumeId,
                    addressId = source.addressId,
                    linkId = link.linkId,
                    revisionId = revisionId,
                    contentKey = contentKey,
                    nodeKey = nodeKey,
                    contentKeyPacket = properties.contentKeyPacket,
                    isNew = false,
                ),
                signer = signer,
                signatureAddress = signatureAddress,
                plaintext = content,
                modificationTime = modificationTime(),
            )
            return link.linkId
        } finally {
            keyring.close(nodeKey)
        }
    }

    /**
     * The file's own modification time, as the attributes carry it.
     *
     * The API's `ModifyTime` is the upload time rather than the file's, so the attributes are the only place the real one
     * travels. A write knows the moment it is writing at, which is what this is; the attribute is read back by whoever
     * wants the file's time rather than the service's.
     */
    private fun modificationTime(): String = now().toString()

    private fun resolver(): ProtonPathResolver =
        resolver ?: throw BackendException("the Proton Drive gateway is not connected")

    private fun requireSource(): ProtonDriveSource =
        source ?: throw BackendException("the Proton Drive gateway is not connected")

    private companion object {
        /**
         * What a create sends as a media type.
         *
         * Proton's own clients send the type they inferred from the name and this one is not told one: `Backend.write`
         * takes bytes and a path, so what it can say is that the type is unknown, which is the type the service stores
         * for such a file.
         */
        const val DEFAULT_MIME_TYPE: String = "application/octet-stream"
    }
}
