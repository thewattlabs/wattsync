package wattsync.core.proton.drive

import wattsync.core.proton.ProtonDriveSourceException
import wattsync.core.proton.ProtonKeyException
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonKeyring
import wattsync.core.proton.ProtonNewFile
import wattsync.core.proton.ProtonNewFolder
import wattsync.core.proton.ProtonNewNode
import wattsync.core.proton.ProtonNodeEntry
import wattsync.core.proton.ProtonNodeSource

/**
 * A Drive tree as a [ProtonNodeSource]: the bodies from [transport], the names and keys from [keyring].
 *
 * This is the join the path language needs and the only place the two halves meet. The key hierarchy is walked once, in
 * Proton's order: the share's split key comes out of the address key, the root folder's key out of the split key, and
 * each child's key out of its *parent folder's* key — so listing a folder unlocks the keys of the folders in it, and a
 * folder deeper in the tree can only be listed after its parent has been. [open] does the first two steps; [children]
 * does the third.
 *
 * Four properties are kept deliberately, and each is a way a tree walk goes wrong:
 *
 * - A name that cannot be decrypted or verified throws. Skipping it would leave a file that exists looking deleted, and
 *   the next backup run would delete its copy on the other side.
 * - A folder that cannot be read throws. Proton's own rule is that a refused listing is not an empty one, and
 *   `ProtonPathResolver` depends on that distinction.
 * - Nothing is cached beyond the run's key handles and the folders it has reached: a listing is one request per page,
 *   never a recursive walk, because walking the tree for every call is the traversal Proton forbids.
 * - The split key is closed as soon as the root is unlocked, so nothing above the tree in use stays readable.
 *
 * The same handles are what a write is made with: a node is created under the folder that holds it, so [newFile] and
 * [newFolder] take the parent's uid and this class does the unlocking, and a folder this run created is remembered by
 * [rememberFolder] for the same reason a listed one is — a write below it needs its key and it is in no listing yet.
 *
 * What a listing does **not** answer yet is the real modification time and the plaintext size, both of which live in a
 * revision's extended attributes rather than on the link: the API's `ModifyTime` is the upload time, which is why
 * [ProtonNodeEntry.modifiedAtEpochMillis] is `null` here rather than a number that would be lie. Reading them means one
 * revision request per file, so it belongs with the download path that already has to fetch the revision — the keyring
 * can read those attributes today (`xattr.json` measures it) and nothing else here has to change when it does.
 */
class ProtonDriveSource(
    private val transport: ProtonDriveTransport,
    private val keyring: ProtonKeyring,
    private val signer: ProtonKeyHandle,
    private val shareId: String,
    private val rootLinkId: String,
    private val linkBatchSize: Int = ProtonDriveTransport.DEFAULT_LINK_BATCH,
) : ProtonNodeSource {

    private val folders = mutableMapOf<String, Folder>()

    private var shareVolumeId = ""

    private var shareAddressId = ""

    /**
     * The volume [open] found for this share; empty until then.
     *
     * Drive's event log is addressed per volume rather than per share, so this is what a cursor belongs to and what an
     * event page is asked for. It is read from the share's own answer rather than configured, because a second source of
     * truth for it could only disagree.
     */
    val volumeId: String get() = shareVolumeId

    /**
     * The address an upload is charged to, from the same share body: `AddressID` is what
     * [`ProtonDriveTransport.requestBlockUpload`] names in a block request.
     *
     * Read here rather than asked for again, because the share has already answered it and a write that fetched it
     * separately could disagree with the share it is writing into.
     */
    val addressId: String get() = shareAddressId

    /**
     * A folder whose key is held: its link id, the key itself, and the `NodeHashKey` its children's names are hashed
     * under.
     *
     * The hash key is kept *encrypted*, exactly as the link carried it: what a name hash needs is the key's use, not the
     * key, and the keyring decrypts it for the length of one hash. Nothing here can read it, which is the point.
     */
    private class Folder(val linkId: String, val key: ProtonKeyHandle, val encryptedHashKey: String)

    /**
     * Unlock the share and the root folder, and answer the root's uid.
     *
     * A locked share is refused rather than mounted empty: its split key needs the address password, and a mount that
     * answered "this account is empty" would be the most destructive possible reading of "I cannot read it".
     */
    suspend fun open(): String {
        val share = transport.share(shareId)
        if (share.locked) {
            throw ProtonDriveError.Locked(
                shareId,
                "the share $shareId is locked: its key needs the address password, which this mount does not hold",
            )
        }
        if (share.volumeId.isEmpty()) {
            throw ProtonDriveError.Malformed(
                "the share $shareId came back without a volume id, so its event log cannot be addressed",
            )
        }
        shareVolumeId = share.volumeId
        shareAddressId = share.addressId
        val split = keyring.unlockChild(
            parent = signer,
            lockedKey = share.key.encodeToByteArray(),
            encryptedPassphrase = share.passphrase.encodeToByteArray(),
            passphraseSignature = share.passphraseSignature.encodeToByteArray(),
            signer = signer,
        )
        val root = transport.link(volumeId, rootLinkId)
        val key = unlockChild(split, root)
        folders[root.linkId] = Folder(root.linkId, key, hashKeyOf(root))
        keyring.close(split)
        return root.linkId
    }

    /**
     * The hash Proton indexes [name] by, under the folder [folderUid]'s own hash key.
     *
     * This is what a write sends and what a listing can be checked against: Proton stores a name's hash beside it, so a
     * name that decrypts and hashes to the stored value is one the service itself agrees with.
     */
    fun nameHash(folderUid: String, name: String): String {
        val folder = folders[folderUid] ?: throw notReached(folderUid)
        return try {
            keyring.lookupHash(folder.key, folder.encryptedHashKey.encodeToByteArray(), name)
        } catch (e: ProtonKeyException) {
            throw ProtonDriveSourceException("a name under $folderUid could not be hashed: ${e.message}", e)
        }
    }

    /**
     * A file's identity, made under the folder [parentUid] and signed by this connection's address key.
     *
     * The write side of [children], and the same reason it is here rather than in a caller: the parent's key is what a
     * new node is made under, and it never leaves this class. What comes back is what a create request sends —
     * everything but the name hash, which is [nameHash]'s, and the content key packet's signature, which the library
     * made with the file's own key.
     */
    fun newFile(parentUid: String, name: String): ProtonNewFile {
        val parent = folders[parentUid] ?: throw notReached(parentUid)
        return try {
            keyring.newFile(parent.key, signer, name)
        } catch (e: ProtonKeyException) {
            throw ProtonDriveSourceException(
                "a file named $name could not be created under $parentUid: ${e.message}",
                e,
            )
        }
    }

    /**
     * A folder's identity and the hash key its own children will be indexed under.
     *
     * The one value a folder needs that a file does not, and it is made here for [newFile]'s reason: the hash key is
     * sealed to the folder's own key, which exists unlocked only for the length of the call.
     */
    fun newFolder(parentUid: String, name: String): ProtonNewFolder {
        val parent = folders[parentUid] ?: throw notReached(parentUid)
        return try {
            keyring.newFolder(parent.key, signer, name)
        } catch (e: ProtonKeyException) {
            throw ProtonDriveSourceException(
                "a folder named $name could not be created under $parentUid: ${e.message}",
                e,
            )
        }
    }

    /**
     * The key of a node that was just created, unlocked through the folder it was created in.
     *
     * A create request carries the node's key locked, so the only way back to it is the passphrase it was sealed with —
     * which is exactly the walk a download makes, one step earlier. The caller closes the handle: what is needed is the
     * length of one revision's attributes, not the run.
     */
    fun newNodeKey(parentUid: String, identity: ProtonNewNode): ProtonKeyHandle {
        val parent = folders[parentUid] ?: throw notReached(parentUid)
        return unlockChild(
            parent.key,
            identity.nodeKey,
            identity.nodePassphrase,
            identity.nodePassphraseSignature,
            parentUid,
        )
    }

    /**
     * Records a folder this run created, so names below it can be hashed and children created in it.
     *
     * A created folder's key is not reachable from a listing — the service has not listed it yet — and a write below it
     * would otherwise be refused with [notReached]. It is held the way a listed folder's is, for the run, because the
     * hash key is a secret only its own key can open and hashing one name needs the key rather than the secret.
     */
    fun rememberFolder(parentUid: String, linkId: String, folder: ProtonNewFolder) {
        folders[linkId] = Folder(linkId, newNodeKey(parentUid, folder.identity), folder.hashKey)
    }

    /**
     * The key of a folder this run has reached, which is the handle a write under it is made with.
     *
     * Handed out rather than closed, for [nameHash]'s reason: a folder's key is the run's, used again for every name
     * hashed under it and every child made in it. A move is the one operation that needs two of them at once — the folder
     * the node leaves, to open its passphrase, and the folder it enters, to seal it again.
     */
    fun folderKey(folderUid: String): ProtonKeyHandle = (folders[folderUid] ?: throw notReached(folderUid)).key

    override suspend fun children(folderUid: String): List<ProtonNodeEntry> {
        val folder = folders[folderUid] ?: throw notReached(folderUid)
        return transport.links(volumeId, folderUid, linkBatchSize).map { link ->
            val name = decryptName(link, folder)
            if (link.isDirectory) {
                val key = unlockChild(folder.key, link)
                folders[link.linkId] = Folder(link.linkId, key, hashKeyOf(link))
            }
            ProtonNodeEntry(
                name = name,
                uid = link.linkId,
                isDirectory = link.isDirectory,
                sizeBytes = link.size,
                modifiedAtEpochMillis = null,
            )
        }
    }

    /**
     * The key of one file, unlocked through the key of the folder it sits in.
     *
     * Kept apart from [folders] on purpose: a file's key is needed for the length of one download and nothing below it
     * descends from it, so the caller closes it rather than this class remembering it for the rest of the run.
     */
    fun fileKey(parentUid: String, link: ProtonLinkDto): ProtonKeyHandle {
        val parent = folders[parentUid] ?: throw notReached(parentUid)
        if (link.isDirectory) {
            throw ProtonDriveSourceException(
                "the link ${link.linkId} is a folder, so it has no file key",
            )
        }
        return unlockChild(parent.key, link)
    }

    /**
     * A link's name, decrypted with the key of the folder that holds it.
     *
     * The feed needs this for an event about a link the index has not placed yet, and the folder is named rather than the
     * link because a name is encrypted to its parent's key — the link id is only what an error message is worth.
     */
    fun nameOf(parentUid: String, encryptedName: String, linkId: String = ""): String {
        val parent = folders[parentUid] ?: throw notReached(parentUid)
        return decryptName(encryptedName, parent, linkId)
    }

    private fun decryptName(link: ProtonLinkDto, parent: Folder): String =
        decryptName(link.encryptedName, parent, link.linkId)

    private fun decryptName(encryptedName: String, parent: Folder, linkId: String): String = try {
        keyring.decryptName(
            parent = parent.key,
            encryptedName = encryptedName.encodeToByteArray(),
            signer = signer,
        )
    } catch (e: ProtonKeyException) {
        throw ProtonDriveSourceException(
            "the name of ${linkId.ifEmpty { "a link" }} could not be read, so this tree cannot be listed safely: ${e.message}",
            e,
        )
    }

    private fun unlockChild(parent: ProtonKeyHandle, link: ProtonLinkDto): ProtonKeyHandle =
        unlockChild(parent, link.nodeKey, link.nodePassphrase, link.nodePassphraseSignature, link.linkId)

    private fun unlockChild(
        parent: ProtonKeyHandle,
        lockedKey: String,
        encryptedPassphrase: String,
        passphraseSignature: String,
        linkId: String,
    ): ProtonKeyHandle = try {
        keyring.unlockChild(
            parent = parent,
            lockedKey = lockedKey.encodeToByteArray(),
            encryptedPassphrase = encryptedPassphrase.encodeToByteArray(),
            passphraseSignature = passphraseSignature.encodeToByteArray(),
            signer = signer,
        )
    } catch (e: ProtonKeyException) {
        throw ProtonDriveSourceException("the key of $linkId could not be unlocked: ${e.message}", e)
    }

    private fun hashKeyOf(link: ProtonLinkDto): String =
        link.folderProperties?.nodeHashKey?.takeIf { it.isNotEmpty() }
            ?: throw ProtonDriveSourceException(
                "the folder ${link.linkId} carries no NodeHashKey, so nothing below it can be verified",
            )

    private fun notReached(folderUid: String) = ProtonDriveSourceException(
        "the folder $folderUid has not been reached: list its parent first, which is what a path walk does",
    )
}
