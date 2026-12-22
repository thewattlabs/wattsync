package wattsync.core.proton

/**
 * A file's content key together with the cipher it belongs to.
 *
 * The two travel as one value because either alone is unusable: the same bytes under a different cipher decrypt to
 * nonsense rather than to an error.
 */
class ProtonContentKey(val algorithm: String, val data: ByteArray)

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
