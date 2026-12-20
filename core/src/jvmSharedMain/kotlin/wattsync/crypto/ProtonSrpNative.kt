package wattsync.crypto

/**
 * Proton's SRP-6a login, answered as three concatenated fields of the modulus width (256 bytes):
 * the client ephemeral, the client proof, and the server proof the client expects back.
 *
 * [clientSecret] is handed over so the reference vector can pin it; an empty array lets the native
 * side draw one, which is what the app does. The modulus and the server ephemeral are validated
 * before they are used, so a hostile server cannot pick the group, and a failure arrives as an
 * [IllegalStateException] with the reason rather than a bare `null`.
 */
object ProtonSrpNative {
    init {
        System.loadLibrary("wattsync_crypto")
    }

    @JvmStatic external fun login(
        password: ByteArray,
        salt: ByteArray,
        modulus: ByteArray,
        serverEphemeral: ByteArray,
        clientSecret: ByteArray,
    ): ByteArray?

    @JvmStatic external fun serverProofMatches(expected: ByteArray, received: ByteArray): Boolean
}
