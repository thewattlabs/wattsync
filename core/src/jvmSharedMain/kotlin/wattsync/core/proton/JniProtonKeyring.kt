package wattsync.core.proton

import wattsync.crypto.ProtonKeyringNative
import wattsync.crypto.Sha1Native

/** [ProtonKeyring] on the Rust core, through `ProtonKeyringNative`. */
class JniProtonKeyring : ProtonKeyring {
    private var id: Long = ProtonKeyringNative.newKeyring()

    override fun unlock(lockedKey: ByteArray, passphrase: ByteArray): ProtonKeyHandle =
        handle("the key") { ProtonKeyringNative.unlock(id, lockedKey, passphrase) }

    override fun unlockAccount(
        lockedKey: ByteArray,
        password: ByteArray,
        keySalt: ByteArray,
    ): ProtonKeyHandle = handle("the account key") {
        ProtonKeyringNative.unlockAccount(id, lockedKey, password, keySalt)
    }

    override fun unlockAddressKey(
        account: ProtonKeyHandle,
        lockedKey: ByteArray,
        encryptedToken: ByteArray,
        tokenSignature: ByteArray,
    ): ProtonKeyHandle = handle("the address key") {
        ProtonKeyringNative.unlockAddress(
            id,
            account.value,
            lockedKey,
            encryptedToken,
            tokenSignature,
        )
    }

    override fun unlockChild(
        parent: ProtonKeyHandle,
        lockedKey: ByteArray,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        signer: ProtonKeyHandle,
    ): ProtonKeyHandle = handle("the child key") {
        ProtonKeyringNative.unlockChild(
            id,
            parent.value,
            lockedKey,
            encryptedPassphrase,
            passphraseSignature,
            signer.value,
        )
    }

    override fun decryptName(
        parent: ProtonKeyHandle,
        encryptedName: ByteArray,
        signer: ProtonKeyHandle,
    ): String = text("the name") {
        ProtonKeyringNative.decryptName(id, parent.value, encryptedName, signer.value)
    }

    override fun unwrapContentKey(
        node: ProtonKeyHandle,
        contentKeyPacket: String,
    ): ProtonContentKey = ProtonKeyJson.contentKey(
        text("the content key") {
            ProtonKeyringNative.unwrapContentKey(
                id,
                node.value,
                contentKeyPacket.encodeToByteArray(),
            )
        },
    )

    override fun decryptXattr(
        node: ProtonKeyHandle,
        encryptedXattr: ByteArray,
        signer: ProtonKeyHandle,
    ): ProtonExtendedAttributes = ProtonKeyJson.attributes(
        text("the extended attributes") {
            ProtonKeyringNative.decryptXattr(id, node.value, encryptedXattr, signer.value)
        },
    )

    override fun encryptXattr(
        node: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        attributes: ProtonExtendedAttributes,
    ): ByteArray = try {
        ProtonKeyringNative.encryptXattr(
            id,
            node.value,
            signer.value,
            ProtonKeyJson.attributesJson(attributes).encodeToByteArray(),
        ) ?: throw ProtonKeyException("the sealed attributes of $node returned nothing")
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "the revision's attributes could not be sealed", e)
    }

    override fun lookupHash(
        folder: ProtonKeyHandle,
        encryptedHashKey: ByteArray,
        name: String,
    ): String = text("the name hash") {
        ProtonKeyringNative.lookupHash(id, folder.value, encryptedHashKey, name.encodeToByteArray())
    }

    override fun verifyBlock(declaredDigest: String, encrypted: ByteArray): Boolean =
        ProtonKeyringNative.verifyBlock(declaredDigest.encodeToByteArray(), encrypted)

    override fun blockDigest(encrypted: ByteArray): String = text("a block's digest") {
        ProtonKeyringNative.blockDigest(encrypted)
    }

    override fun contentDigest(plaintext: ByteArray): String = text("a file's plaintext digest") {
        ProtonKeyringNative.contentDigest(plaintext)
    }

    override fun verifyManifest(
        signer: ProtonKeyHandle,
        digests: List<String>,
        signature: ByteArray,
    ) {
        try {
            ProtonKeyringNative.verifyManifest(id, signer.value, digests.toTypedArray(), signature)
        } catch (e: IllegalStateException) {
            throw ProtonKeyException(e.message ?: "the revision's manifest did not verify", e)
        }
    }

    override fun moveNode(
        oldParent: ProtonKeyHandle,
        newParent: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        encryptedPassphrase: ByteArray,
        passphraseSignature: ByteArray,
        name: String,
    ): ProtonMoveTarget = try {
        val json = ProtonKeyringNative.moveNode(
            id,
            oldParent.value,
            newParent.value,
            signer.value,
            encryptedPassphrase,
            passphraseSignature,
            name.encodeToByteArray(),
        ) ?: throw ProtonKeyException("the move of $name returned nothing")
        ProtonKeyJson.moveTarget(json.decodeToString())
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "the node could not be re-encrypted for its new parent", e)
    }

    override fun signManifest(signer: ProtonKeyHandle, digests: List<String>): ByteArray = try {
        ProtonKeyringNative.signManifest(id, signer.value, digests.toTypedArray())
            ?: throw ProtonKeyException("the manifest signature of $signer returned nothing")
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "the manifest could not be signed", e)
    }

    override fun newNode(
        parent: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        name: String,
    ): ProtonNewNode = try {
        val json = ProtonKeyringNative.newNode(id, parent.value, signer.value, name.encodeToByteArray())
            ?: throw ProtonKeyException("the identity of a new node returned nothing")
        ProtonKeyJson.newNode(json.decodeToString())
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "a node's identity could not be generated", e)
    }

    override fun newFolder(
        parent: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        name: String,
    ): ProtonNewFolder = try {
        val json = ProtonKeyringNative.newFolder(id, parent.value, signer.value, name.encodeToByteArray())
            ?: throw ProtonKeyException("the identity of a new folder returned nothing")
        ProtonKeyJson.newFolder(json.decodeToString())
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "a folder's identity could not be generated", e)
    }

    override fun newFile(
        parent: ProtonKeyHandle,
        signer: ProtonKeyHandle,
        name: String,
    ): ProtonNewFile = try {
        val json = ProtonKeyringNative.newFile(id, parent.value, signer.value, name.encodeToByteArray())
            ?: throw ProtonKeyException("the identity of a new file returned nothing")
        ProtonKeyJson.newFile(json.decodeToString())
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "a file's identity could not be generated", e)
    }

    override fun publicKeyArmor(handle: ProtonKeyHandle): ByteArray = try {
        ProtonKeyringNative.publicKeyArmor(id, handle.value)
            ?: throw ProtonKeyException("the public key of ${handle} returned nothing")
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "the public key of ${handle} could not be read", e)
    }

    override fun fingerprint(handle: ProtonKeyHandle): String = text("the fingerprint") {
        ProtonKeyringNative.fingerprint(id, handle.value)
    }

    override fun contentDigestStream(): ProtonContentDigest = JniContentDigest(Sha1Native.sha1New())

    override fun close(handle: ProtonKeyHandle): Boolean = try {
        ProtonKeyringNative.closeHandle(id, handle.value)
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "${handle} could not be closed", e)
    }

    override val handleCount: Int
        get() = try {
            ProtonKeyringNative.handleCount(id)
        } catch (e: IllegalStateException) {
            throw ProtonKeyException(e.message ?: "the keyring's keys could not be counted", e)
        }

    override fun close() {
        val closing = id
        if (closing == 0L) {
            return
        }
        id = 0
        ProtonKeyringNative.closeKeyring(closing)
    }


    override fun blockSignature(
        signer: ProtonKeyHandle,
        fileKey: ProtonKeyHandle,
        plaintext: ByteArray,
    ): ByteArray = try {
        ProtonKeyringNative.blockSignature(id, signer.value, fileKey.value, plaintext)
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "the block could not be signed", e)
    }

    override fun verificationToken(contentKeyPacket: String, encrypted: ByteArray): ByteArray = try {
        ProtonKeyringNative.verificationToken(id, contentKeyPacket.encodeToByteArray(), encrypted)
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "the verification token could not be made", e)
    }

    private fun handle(what: String, call: () -> Long): ProtonKeyHandle = try {
        ProtonKeyHandle(call())
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "$what could not be unlocked", e)
    }

    private fun text(what: String, call: () -> ByteArray?): String = try {
        call()?.decodeToString() ?: throw ProtonKeyException("$what returned nothing")
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "$what could not be read", e)
    }

    private class JniContentDigest(private val handle: Long) : ProtonContentDigest {
        override fun update(buffer: ByteArray, offset: Int, length: Int) {
            Sha1Native.sha1Update(handle, buffer, offset, length)
        }

        override fun finishHex(): String = Sha1Native.sha1FinishHex(handle).decodeToString()

        override fun close() {
            Sha1Native.sha1Close(handle)
        }
    }
}
