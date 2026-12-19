package wattsync.core.proton

interface ProtonCrypto {
    fun derivePassphraseKey(passphrase: ByteArray, salt: ByteArray, iterations: Int, outputLen: Int): ByteArray

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray

    fun encryptContent(key: ByteArray, plaintext: ByteArray): ByteArray

    fun decryptContent(key: ByteArray, ciphertext: ByteArray): ByteArray

    fun generateSessionKey(): ByteArray

    fun generateSalt(): ByteArray

    fun sha256(data: ByteArray): ByteArray

    fun base64Encode(data: ByteArray): String

    fun base64Decode(data: String): ByteArray

    fun srpComputeSession(
        modulusHex: String,
        generator: Int,
        username: String,
        password: String,
        salt: ByteArray,
        serverPublicKey: ByteArray,
    ): SrpSessionResult
}

data class SrpSessionResult(
    val sessionKey: ByteArray,
    val clientProof: ByteArray,
    val clientPublicKey: ByteArray,
)
