package wattsync.core.proton

import wattsync.crypto.ProtonKeyNative

/** [ProtonContentCipher] on the Rust core, through `ProtonKeyNative`. */
class JniProtonContentCipher : ProtonContentCipher {
    override fun encryptBlock(contentKey: ProtonContentKey, plaintext: ByteArray): ByteArray =
        block("the block") {
            ProtonKeyNative.encryptBlock(contentKey.algorithm.encodeToByteArray(), contentKey.data, plaintext)
        }

    override fun decryptBlock(contentKey: ProtonContentKey, encrypted: ByteArray): ByteArray =
        block("the block") {
            ProtonKeyNative.decryptBlock(contentKey.algorithm.encodeToByteArray(), contentKey.data, encrypted)
        }

    private fun block(what: String, call: () -> ByteArray?): ByteArray = try {
        call() ?: throw ProtonKeyException("$what came back empty")
    } catch (e: IllegalStateException) {
        throw ProtonKeyException(e.message ?: "$what could not be read", e)
    }
}
