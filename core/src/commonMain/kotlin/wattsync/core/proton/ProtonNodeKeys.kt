package wattsync.core.proton

/**
 * A file's content key together with the cipher it belongs to.
 *
 * The two travel as one value because either alone is unusable: the same bytes under a different cipher decrypt to
 * nonsense rather than to an error.
 */
class ProtonContentKey(val algorithm: String, val data: ByteArray)

/**
 * The identity of a node that does not exist yet: its key, the passphrase that key is locked with, and its name.
 *
 * This is what a create request carries as `Name`, `NodeKey`, `NodePassphrase` and `NodePassphraseSignature`, and the
 * passphrase is *encrypted to the folder* rather than handed over: the one value that would open the node — and with it
 * every block a later upload stores under it — was drawn inside the library, used to lock the key, sealed to the parent
 * and dropped. A caller can send these values; it cannot read the node it just asked for, which is why an upload's next
 * steps still go through the keyring and the folder's key.
 */
class ProtonNewNode(
    val encryptedName: String,
    val nodeKey: String,
    val nodePassphrase: String,
    val nodePassphraseSignature: String,
)

/**
 * A folder's identity and the key its own children's names are hashed under.
 *
 * The hash key is the one value a folder needs that a file does not: every name below it is indexed by an HMAC of itself
 * under this key, so two folders hash the same name differently and the service cannot correlate them across a tree. It
 * travels sealed to the folder's own key, which is why nothing here can read it — the folder, once created, is read back
 * through [`ProtonKeyring.decryptXattr`]'s siblings in `ProtonDriveSource`.
 */
class ProtonNewFolder(val identity: ProtonNewNode, val hashKey: String)

/**
 * A file's identity, the content key its blocks are encrypted with, and the packet that carries that key to the file.
 *
 * [contentKey] is the only key material a write holds, because blocks are encrypted with it; [contentKeyPacket] and
 * [contentKeyPacketSignature] are what the create request sends, so a later download recovers the same key from the file's
 * node key rather than needing anything else.
 */
class ProtonNewFile(
    val identity: ProtonNewNode,
    val contentKey: ProtonContentKey,
    val contentKeyPacket: String,
    val contentKeyPacketSignature: String,
)


/**
 * What changes about a node when it moves: the name the new folder will read, and the passphrase that opens it there.
 *
 * Two values and no third. A node's own key is unchanged by a move, and so is the detached signature over its passphrase —
 * that signature is over the *plaintext*, so re-encrypting the passphrase to the new parent leaves it just as true, which
 * is why a move sends no new one. Everything below the node travels with it untouched, because children are encrypted to
 * the node rather than to its parent.
 */
class ProtonMoveTarget(
    val encryptedName: String,
    val nodePassphrase: String,
)

/**
 * What a revision says about its ciphertext.
 *
 * The modification time here is the real one — the API's own `ModifyTime` is the upload time — and the plaintext size,
 * the size of each block and the digests are what a download is checked against.
 */
class ProtonExtendedAttributes(
    val modificationTime: String,
    val sizeBytes: Long,
    val blockSizes: List<Long>,
    val digests: Map<String, String>,
)

/**
 * The keys below an address key, and what those keys encrypt.
 *
 * Proton nests them: a share key, then a link or node key, each locked with a passphrase that the level above encrypts
 * to and signs. Every unlock takes the parent key and its passphrase, verifies the passphrase signature against the
 * signer key before the passphrase is used, and answers with the child's fingerprint — the key itself never leaves the
 * native library, so an unencrypted private key has no reason to reach the JVM heap.
 *
 * What the node keys then carry is here too: a node's name, the hash a name is indexed by, a file's content key and a
 * revision's extended attributes.
 */
interface ProtonNodeKeys {
    fun unlockChildKey(
        lockedKey: ByteArray,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        parentLockedKey: ByteArray,
        parentPassphrase: ByteArray,
        signerPublicKey: ByteArray,
    ): String

    fun decryptName(
        encryptedName: ByteArray,
        parentLockedKey: ByteArray,
        parentPassphrase: ByteArray,
        signerPublicKey: ByteArray,
    ): String

    fun lookupHash(name: String, hashKey: ByteArray): String

    fun unwrapContentKey(
        contentKeyPacket: String,
        nodeLockedKey: ByteArray,
        nodePassphrase: ByteArray,
    ): ProtonContentKey

    fun decryptXattr(
        encryptedXattr: ByteArray,
        nodeLockedKey: ByteArray,
        nodePassphrase: ByteArray,
        signerPublicKey: ByteArray,
    ): ProtonExtendedAttributes

    /**
     * The armored public half of a private key, which is what the checks above take.
     *
     * A caller holds the signer's key locked and needs only its public half to verify a name or a set of attributes,
     * so the two are separate calls rather than an unlock that happens to be discarded.
     */
    fun publicKeyArmor(lockedKey: ByteArray, passphrase: ByteArray): ByteArray
}
