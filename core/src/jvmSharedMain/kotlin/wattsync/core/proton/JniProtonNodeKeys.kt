package wattsync.core.proton

import wattsync.crypto.ProtonKeyNative

/**
 * [ProtonNodeKeys] on the Rust core, through `ProtonKeyNative`.
 *
 * The native side answers with JSON only where a value has no bytes-only form: a content key carries its algorithm and
 * its extended attributes their field names, and the bytes inside are base64.
 */
class JniProtonNodeKeys : ProtonNodeKeys {
    override fun unlockChildKey(
        lockedKey: ByteArray,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        parentLockedKey: ByteArray,
        parentPassphrase: ByteArray,
        signerPublicKey: ByteArray,
    ): String = text("the child key") {
        ProtonKeyNative.unlockChildKey(
            lockedKey,
            encryptedPassphrase,
            passphraseSignature,
            parentLockedKey,
            parentPassphrase,
            signerPublicKey,
        )
    }

    override fun decryptName(
        encryptedName: ByteArray,
        parentLockedKey: ByteArray,
        parentPassphrase: ByteArray,
        signerPublicKey: ByteArray,
    ): String = text("the name") {
        ProtonKeyNative.decryptName(encryptedName, parentLockedKey, parentPassphrase, signerPublicKey)
    }

    override fun lookupHash(name: String, hashKey: ByteArray): String = text("the hash") {
        ProtonKeyNative.lookupHash(name.encodeToByteArray(), hashKey)
    }

    override fun unwrapContentKey(
        contentKeyPacket: String,
        nodeLockedKey: ByteArray,
        nodePassphrase: ByteArray,
    ): ProtonContentKey {
        val json = text("the content key") {
            ProtonKeyNative.unwrapContentKey(
                contentKeyPacket.encodeToByteArray(),
                nodeLockedKey,
                nodePassphrase,
            )
        }
        return ProtonKeyJson.contentKey(json)
    }

    override fun decryptXattr(
        encryptedXattr: ByteArray,
        nodeLockedKey: ByteArray,
        nodePassphrase: ByteArray,
        signerPublicKey: ByteArray,
    ): ProtonExtendedAttributes {
        val json = text("the extended attributes") {
            ProtonKeyNative.decryptXattr(encryptedXattr, nodeLockedKey, nodePassphrase, signerPublicKey)
        }
        return ProtonKeyJson.attributes(json)
    }

    override fun publicKeyArmor(lockedKey: ByteArray, passphrase: ByteArray): ByteArray =
        try {
            ProtonKeyNative.publicKeyArmor(lockedKey, passphrase)
                ?: throw ProtonKeyException("the public key of a key returned nothing")
        } catch (e: IllegalStateException) {
            throw ProtonKeyException(e.message ?: "the public key of a key could not be derived", e)
        }

    private fun text(what: String, call: () -> ByteArray?): String = try {
        call()?.decodeToString() ?: throw ProtonKeyException("$what returned nothing")
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "$what could not be read", e)
    }
}
