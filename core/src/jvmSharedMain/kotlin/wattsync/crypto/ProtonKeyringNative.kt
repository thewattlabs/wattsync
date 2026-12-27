package wattsync.crypto

/**
 * The native keyring surface.
 *
 * A keyring is an id and a key is a handle: no call here answers private key material, and the keys stay in the native
 * library, where a caller can only name them. The one vector-returning call is [publicKeyArmor], which answers a public
 * key.
 */
object ProtonKeyringNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    /**
     * The armored signature a v2 block-place request carries beside a block.
     *
     * The plaintext is signed by the content signing key and sealed to the file key, in the library; what comes back is
     * what the request body holds.
     */
    @JvmStatic external fun blockSignature(
        keyring: Long,
        signer: Long,
        fileKey: Long,
        plaintext: ByteArray,
    ): ByteArray

    /** The verification token a v2 block-place request carries beside a block, from the revision's content key packet. */
    @JvmStatic external fun verificationToken(
        keyring: Long,
        contentKeyPacket: ByteArray,
        encrypted: ByteArray,
    ): ByteArray

    @JvmStatic external fun newKeyring(): Long

    @JvmStatic external fun closeKeyring(keyring: Long): Boolean

    @JvmStatic external fun unlock(
        keyring: Long,
        lockedKey: ByteArray,
        passphrase: ByteArray,
    ): Long

    /**
     * The account key, unlocked from the login password and its own salt — the derivation stays in the library, so the
     * passphrase the key is locked with never crosses.
     */
    @JvmStatic external fun unlockAccount(
        keyring: Long,
        lockedKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): Long

    /** An address key, unlocked through the token its account key holds. */
    @JvmStatic external fun unlockAddress(
        keyring: Long,
        account: Long,
        lockedKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
    ): Long

    @JvmStatic external fun unlockChild(
        keyring: Long,
        parent: Long,
        lockedKey: ByteArray,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        signer: Long,
    ): Long

    @JvmStatic external fun decryptName(
        keyring: Long,
        parent: Long,
        encryptedName: ByteArray,
        signer: Long,
    ): ByteArray?

    @JvmStatic external fun unwrapContentKey(
        keyring: Long,
        node: Long,
        contentKeyPacket: ByteArray,
    ): ByteArray?

    @JvmStatic external fun decryptXattr(
        keyring: Long,
        node: Long,
        encryptedXattr: ByteArray,
        signer: Long,
    ): ByteArray?

    /**
     * The `XAttr` an upload commits, sealed from the attributes the caller describes.
     *
     * Answers armor, the inverse of [decryptXattr], which takes armor and answers JSON.
     */
    @JvmStatic external fun encryptXattr(
        keyring: Long,
        node: Long,
        signer: Long,
        attributes: ByteArray,
    ): ByteArray?

    /**
     * The hash Proton indexes a name by, computed with the folder's own hash key inside the library.
     *
     * The folder's `NodeHashKey` is a symmetric secret no caller has any use for on its own, so what crosses here is the
     * encrypted key and the name, and what comes back is the hex digest the service stores.
     */
    /**
     * Whether a block's bytes hash to the digest its revision declares.
     *
     * The one call here that needs no keyring: Proton's `Block.Hash` is the SHA-256 of the ciphertext, so verifying it
     * takes no secret — and it belongs in the library with the rest of the crypto rather than in a Kotlin digest.
     */
    @JvmStatic external fun verifyBlock(
        declaredDigest: ByteArray,
        block: ByteArray,
    ): Boolean

    /**
     * The digest a revision declares beside a block, computed over the ciphertext an upload is about to send.
     *
     * The writer's half of [verifyBlock]: Proton stores a block under the digest its upload declared, so the value is
     * the library's to produce for the same reason it is the library's to check.
     */
    @JvmStatic external fun blockDigest(block: ByteArray): ByteArray?

    /** The plaintext digest a revision's attributes declare: the hex SHA-1 of the whole file. */
    @JvmStatic external fun contentDigest(plaintext: ByteArray): ByteArray?

    /**
     * Whether a revision's `ManifestSignature` covers the digests its blocks declare.
     *
     * The digests cross as the base64 text the revision carries: the signed bytes are the decoded digests concatenated in
     * that order, so the library assembles the manifest rather than a caller doing it in Kotlin.
     */
    @JvmStatic external fun verifyManifest(
        keyring: Long,
        signer: Long,
        digests: Array<String>,
        signature: ByteArray,
    )

    /**
     * The detached signature an upload commits, over the same digests [verifyManifest] checks.
     *
     * Answers armor, because that is what a revision's `ManifestSignature` holds.
     */
    /**
     * The identity of a node that does not exist yet: its key, the passphrase that key is locked with, and its name.
     *
     * Four armors cross back as JSON, and none of them is a key this side can use: the passphrase is encrypted to the
     * folder the node is created in, and the one that opens it never leaves the library.
     */
    @JvmStatic external fun newNode(
        keyring: Long,
        parent: Long,
        signer: Long,
        name: ByteArray,
    ): ByteArray?

    /**
     * A folder's identity and the hash key its own children will be indexed under.
     *
     * The hash key is sealed to the folder's own key inside the library, so it crosses as armor nothing here can read.
     */
    @JvmStatic external fun newFolder(
        keyring: Long,
        parent: Long,
        signer: Long,
        name: ByteArray,
    ): ByteArray?

    /**
     * A file's identity, its content key and the two values that carry that key to the file's own node key.
     */
    @JvmStatic external fun newFile(
        keyring: Long,
        parent: Long,
        signer: Long,
        name: ByteArray,
    ): ByteArray?

    /**
     * A node's name and passphrase, re-encrypted to the folder it is moving into.
     *
     * The passphrase is opened with the folder the node leaves and sealed to the folder it enters, inside the library: what
     * crosses here is armor for a request body and no key material at all.
     */
    @JvmStatic external fun moveNode(
        keyring: Long,
        oldParent: Long,
        newParent: Long,
        signer: Long,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        name: ByteArray,
    ): ByteArray?

    @JvmStatic external fun signManifest(
        keyring: Long,
        signer: Long,
        digests: Array<String>,
    ): ByteArray?

    @JvmStatic external fun lookupHash(
        keyring: Long,
        folder: Long,
        encryptedHashKey: ByteArray,
        name: ByteArray,
    ): ByteArray?

    @JvmStatic external fun publicKeyArmor(keyring: Long, handle: Long): ByteArray?

    @JvmStatic external fun fingerprint(keyring: Long, handle: Long): ByteArray?

    @JvmStatic external fun closeHandle(keyring: Long, handle: Long): Boolean

    @JvmStatic external fun handleCount(keyring: Long): Int
}
