package wattsync.core.mega

import wattsync.core.spi.BackendException
import wattsync.crypto.MegaCryptoNative

class JniMegaCrypto : MegaCrypto {
    private fun call(block: () -> ByteArray?): ByteArray = try {
        block() ?: throw BackendException("native mega crypto call returned no data")
    } catch (e: IllegalStateException) {
        throw BackendException(e.message ?: "native mega crypto call failed", e)
    }

    override fun deriveMasterKey(email: String, password: String): ByteArray = call {
        MegaCryptoNative.deriveMasterKey(email.encodeToByteArray(), password.encodeToByteArray())
    }

    override fun deriveLoginHash(masterKey: ByteArray, email: String): String =
        call { MegaCryptoNative.deriveLoginHash(masterKey, email.encodeToByteArray()) }.decodeToString()

    override fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray = call {
        MegaCryptoNative.aesEcbEncrypt(key, data)
    }

    override fun aesEcbDecrypt(key: ByteArray, data: ByteArray): ByteArray = call {
        MegaCryptoNative.aesEcbDecrypt(key, data)
    }

    override fun aesCtrEncrypt(key: ByteArray, data: ByteArray): ByteArray = call {
        MegaCryptoNative.aesCtrEncrypt(key, data)
    }

    override fun aesCtrDecrypt(key: ByteArray, data: ByteArray): ByteArray = call {
        MegaCryptoNative.aesCtrDecrypt(key, data)
    }

    override fun encryptAttributes(key: ByteArray, plaintext: ByteArray): ByteArray = call {
        MegaCryptoNative.encryptAttributes(key, plaintext)
    }

    override fun decryptAttributes(key: ByteArray, ciphertext: ByteArray): ByteArray = call {
        MegaCryptoNative.decryptAttributes(key, ciphertext)
    }

    override fun unwrapNodeKey(encryptedKey: ByteArray, masterKey: ByteArray): ByteArray = call {
        MegaCryptoNative.unwrapNodeKey(encryptedKey, masterKey)
    }

    override fun generateNodeKey(): ByteArray = call {
        MegaCryptoNative.generateNodeKey()
    }

    override fun generateRandomKey(): ByteArray = call {
        MegaCryptoNative.generateRandomKey()
    }

    override fun base64EncodeUrlsafe(data: ByteArray): String =
        call { MegaCryptoNative.base64EncodeUrlsafe(data) }.decodeToString()

    override fun base64DecodeUrlsafe(data: String): ByteArray = call {
        MegaCryptoNative.base64DecodeUrlsafe(data.encodeToByteArray())
    }

    override fun sha256(data: ByteArray): ByteArray = call {
        MegaCryptoNative.sha256(data)
    }
}
