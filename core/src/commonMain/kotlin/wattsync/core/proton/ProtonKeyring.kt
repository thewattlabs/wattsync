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

    fun publicKeyArmor(handle: ProtonKeyHandle): ByteArray

    fun fingerprint(handle: ProtonKeyHandle): String

    fun close(handle: ProtonKeyHandle): Boolean

    val handleCount: Int

    override fun close()
}
