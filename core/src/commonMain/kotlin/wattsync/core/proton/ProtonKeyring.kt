package wattsync.core.proton

/**
 * A key a keyring holds, as a number.
 *
 * The number means nothing outside the keyring that issued it: it is not a fingerprint, not an offset a caller can
 * compute, and not stable across keyrings. It is what a caller keeps between calls instead of the key itself.
 */
class ProtonKeyHandle(val value: Long) {
    override fun toString(): String = "key handle $value"
}

/**
 * The unlocked keys a run holds, addressed by handle.
 *
 * [ProtonNodeKeys] takes key material per call, which is right for one unlock and wrong for a tree walk: a parent key
 * is needed again for each of its children, and passing it back in each time would mean handing it out first. A
 * keyring keeps the keys instead, so a child is unlocked *through its parent's handle* and no decrypted key travels to
 * a caller or back.
 *
 * [close] retires a handle, after which using it is a [ProtonKeyException] rather than an accidental success; closing
 * twice is not an error, because a caller unwinding a walk should not have to remember which keys it already dropped.
 * Closing the keyring itself wipes every key it still holds.
 *
 * No method here returns private key material, which is the point of the type rather than a rule about it.
 */
interface ProtonKeyring : AutoCloseable {
    fun unlock(lockedKey: ByteArray, passphrase: ByteArray): ProtonKeyHandle

    /**
     * Unlock the account key with the login password and its own salt, and keep it.
     *
     * The account key's passphrase is not one a caller ever holds: it is derived from the login password and the
     * per-key salt `/core/v4/keys/salts` returns. That derivation therefore happens inside the library rather than
     * beside every caller that wants the key, and the handle it answers is what the address keys below it are
     * unlocked through.
     */
    fun unlockAccount(lockedKey: ByteArray, password: ByteArray, keySalt: ByteArray): ProtonKeyHandle

    /**
     * Unlock an address key through the passphrase the service encrypted to the account key it belongs to.
     *
     * The passphrase is carried rather than derived: [encryptedToken] is the key's `Token` field, an OpenPGP message
     * encrypted to the account key, and [tokenSignature] the detached signature over that passphrase — verified
     * before the address key is unlocked, because a service that could hand over a passphrase it chose together with
     * a key of its own choosing would hold the address.
     */
    fun unlockAddressKey(
        account: ProtonKeyHandle,
        lockedKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
    ): ProtonKeyHandle

    fun unlockChild(
        parent: ProtonKeyHandle,
        lockedKey: ByteArray,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        signer: ProtonKeyHandle,
    ): ProtonKeyHandle

    fun decryptName(
        parent: ProtonKeyHandle,
        encryptedName: ByteArray,
        signer: ProtonKeyHandle,
    ): String

    fun unwrapContentKey(node: ProtonKeyHandle, contentKeyPacket: String): ProtonContentKey

    fun decryptXattr(
        node: ProtonKeyHandle,
        encryptedXattr: ByteArray,
        signer: ProtonKeyHandle,
    ): ProtonExtendedAttributes

    /**
     * Seal a revision's attributes into the `XAttr` an upload commits.
     *
     * [decryptXattr]'s mirror: the same envelope, encrypted to the node key and signed by the address key *inside* the
     * message, so a reader decrypts it and verifies the signature in one pass — which is what Proton's own client and this
     * one both do. The sizes and digests travel here because a later download is validated against them, and they are
     * signed because only the address key can say they are the file's.
     */
    fun encryptXattr(
        node: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        attributes: ProtonExtendedAttributes,
    ): ByteArray

    /**
     * The hash Proton indexes a name by.
     *
     * A folder's `NodeHashKey` arrives as a message its own key encrypts — a symmetric secret that proves nothing and is
     * useful only for making two names in that folder hash the same way — so it is decrypted and used inside the library
     * and never handed out. The answer is the hex digest the service stores.
     */
    fun lookupHash(
        folder: ProtonKeyHandle,
        encryptedHashKey: ByteArray,
        name: String,
    ): String

    /**
     * Whether [encrypted] hashes to [declaredDigest], the base64 SHA-256 a revision declares beside a block.
     *
     * This is the one question here that needs no key: Proton records the digest over the block's *ciphertext*, so a
     * transfer can be checked before anything is decrypted. It is answered in the library so that the digest and the
     * comparison live next to the rest of the crypto, and so a block that arrived truncated is refused instead of being
     * handed on to be decrypted into garbage.
     */
    fun verifyBlock(declaredDigest: String, encrypted: ByteArray): Boolean

    /**
     * The digest an upload declares beside [encrypted]: the base64 SHA-256 [verifyBlock] checks a download against.
     *
     * This is the writer's half of [verifyBlock], and the reason both are here rather than one on each side of the
     * boundary: a block is stored under the digest its upload declared and that digest is what the revision's manifest
     * signature covers, so computing it anywhere but next to the check could commit a file this client cannot read back.
     */
    fun blockDigest(encrypted: ByteArray): String

    /**
     * The plaintext digest a revision's attributes declare: the lowercase hex SHA-1 of the whole file.
     *
     * Proton's `Digests.SHA1` is one digest over the file rather than one per block — block after block is fed into a
     * single hash — so this takes the file and the name says so.
     */
    fun contentDigest(plaintext: ByteArray): String

    /**
     * Check the signature a revision carries over its own block digests.
     *
     * The signed value is a *manifest*: the digests a revision declares, decoded and concatenated in block order, signed
     * detached by the address key of whoever uploaded the file. It is the root of a download rather than one more check
     * beside the block digests — those digests are in the revision body, so a manifest that verifies pins every block
     * before one of them is fetched, and each block is then checked against its own digest separately.
     *
     * The digests are handed over as the base64 text the revision carries and the framing stays in the library, because
     * what is signed is the bytes rather than the text and the order is the revision's. A digest that is not base64, a
     * signature that does not parse and a signature made by another key are all refused with a [ProtonKeyException]:
     * nothing is downloaded on the strength of any of them, and each refusal says which of them it was.
     */
    fun verifyManifest(
        signer: ProtonKeyHandle,
        digests: List<String>,
        signature: ByteArray,
    )

    /**
     * A node's name and passphrase, re-encrypted to the folder it is moving into.
     *
     * A name is encrypted to the folder that holds it and so is the passphrase its own key is locked with, which makes a
     * move the one operation that has to open the second: [oldParent] opens it, [newParent] seals it again, and neither
     * value reaches a caller — the passphrase that comes out of that unwrap is the one thing a move could leak, and it
     * does not leave the library.
     *
     * [signer] signs the new name and is *checked* against the signature [passphraseSignature] already carries, so a node
     * whose passphrase somebody else signed is refused rather than moved into a state no reader would accept. Nothing
     * here has to produce a new signature: the one the service holds is over the plaintext and stays true.
     */
    fun moveNode(
        oldParent: ProtonKeyHandle,
        newParent: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        name: String,
    ): ProtonMoveTarget

    /**
     * The detached signature an upload commits as a revision's `ManifestSignature`.
     *
     * The mirror of [verifyManifest] over the same value — the digests, decoded and concatenated in block order — so an
     * upload and a download cannot disagree about what the signature covers. What comes back is armor, which is what the
     * commit body carries; the key that made it stays inside the library, and this is the only call here that produces a
     * secret rather than answering a question about one.
     */
    fun signManifest(signer: ProtonKeyHandle, digests: List<String>): ByteArray    /**
     * The armored signature a v2 block-place request carries beside a block.
     *
     * A detached signature over [plaintext] by the content signing key, sealed to the file key and armored — the value
     * the reference client builds in `EncryptContentBlockAsync`. Nothing on this side checks it: a revision's integrity
     * root is the manifest signature, and this is a field the service wants on upload.
     */
    fun blockSignature(signer: ProtonKeyHandle, fileKey: ProtonKeyHandle, plaintext: ByteArray): ByteArray

    /**
     * The verification token a v2 block-place request carries beside a block.
     *
     * The last 32 bytes of the revision's content key packet, XORed with the head of the ciphertext. [contentKeyPacket]
     * is that packet as the link carries it, base64.
     */
    fun verificationToken(contentKeyPacket: String, encrypted: ByteArray): ByteArray



    /**
     * The identity of a node that does not exist yet, generated under the folder whose key is [parent].
     *
     * The mirror of [unlockChild] over a key that does not exist yet: a fresh key is created and locked with a passphrase
     * that never leaves the library, the name and the passphrase are encrypted to [parent], and [signer] — the address key —
     * signs both. Only that address key can say the name is the account's, which is why the new node does not sign its own:
     * the service can read the folder it was created in.
     */
    fun newNode(parent: ProtonKeyHandle, signer: ProtonKeyHandle, name: String): ProtonNewNode

    /**
     * A folder's identity and the hash key its own children will be indexed under.
     *
     * [newNode] plus the one value a folder needs that a file does not. Both are generated in one call because the hash
     * key is sealed to the folder's own key, which exists unlocked only for the length of that call.
     */
    fun newFolder(parent: ProtonKeyHandle, signer: ProtonKeyHandle, name: String): ProtonNewFolder

    /**
     * A file's identity and the content key its blocks are encrypted with.
     *
     * Same call shape as [newFolder] and for the same reason: the content key is wrapped for the file's own key, which
     * exists unlocked only while the file's identity is being made.
     */
    fun newFile(parent: ProtonKeyHandle, signer: ProtonKeyHandle, name: String): ProtonNewFile

    fun publicKeyArmor(handle: ProtonKeyHandle): ByteArray

    fun fingerprint(handle: ProtonKeyHandle): String

    /**
     * The XAttr's plaintext SHA-1, fed a block at a time.
     *
     * An upload that streams its blocks never holds the file [contentDigest] wants, and the digest is only known once the
     * last block has gone past, so the hasher is named by a handle and finished at commit.
     */
    fun contentDigestStream(): ProtonContentDigest

    fun close(handle: ProtonKeyHandle): Boolean

    val handleCount: Int

    override fun close()
}

/**
 * A plaintext SHA-1 that is fed as the file arrives rather than all at once.
 *
 * The same value [ProtonKeyring.contentDigest] answers, computed while an upload streams its blocks; [finishHex] does not
 * consume the handle, so a failed write can still close it.
 */
interface ProtonContentDigest : AutoCloseable {
    fun update(buffer: ByteArray, offset: Int, length: Int)

    /** The digest so far, as the lower-case hex the XAttr declares. */
    fun finishHex(): String

    override fun close()
}
