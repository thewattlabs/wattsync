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

    /**
     * The modulus out of the clear-signed message `/auth/info` returns it in.
     *
     * The signature is not verified — that needs Proton's public key and an OpenPGP verifier — so
     * what protects the login from a substituted group is the validation [login] applies to the
     * modulus itself.
     */
    @JvmStatic external fun modulusFromClearSigned(armored: ByteArray): ByteArray?

    @JvmStatic external fun serverProofMatches(expected: ByteArray, received: ByteArray): Boolean
}
