package wattsync.core.proton

import wattsync.crypto.ProtonSrpNative

/**
 * [ProtonSrp] on the Rust core, through `ProtonSrpNative`.
 *
 * The native layer answers with the three proofs as one buffer of three 256-byte fields — the
 * modulus width, which the native side validates before it computes anything — so the split below
 * cannot be wrong about a group it accepted.
 */
class JniProtonSrp : ProtonSrp {
    override fun login(
        password: ByteArray,
        salt: ByteArray,
        signedModulus: ByteArray,
        serverEphemeral: ByteArray,
    ): ProtonSrpProofs {
        val modulus = try {
            ProtonSrpNative.modulusFromClearSigned(signedModulus)
        } catch (e: IllegalStateException) {
            throw ProtonAuthException(
                e.message ?: "the modulus armour could not be unwrapped",
                ProtonAuthFailure.MALFORMED_RESPONSE,
                e,
            )
        } ?: throw ProtonAuthException(
            "the modulus armour could not be unwrapped",
            ProtonAuthFailure.MALFORMED_RESPONSE,
        )

        val proofs = try {
            ProtonSrpNative.login(password, salt, modulus, serverEphemeral, ByteArray(0))
        } catch (e: IllegalStateException) {
            throw ProtonAuthException(
                e.message ?: "the SRP login failed",
                ProtonAuthFailure.INVALID_GROUP,
                e,
            )
        } ?: throw ProtonAuthException("the SRP login produced no proofs", ProtonAuthFailure.INVALID_GROUP)

        if (proofs.size != FIELD_LEN * 3) {
            throw ProtonAuthException(
                "the SRP login answered ${proofs.size} bytes instead of ${FIELD_LEN * 3}",
                ProtonAuthFailure.MALFORMED_RESPONSE,
            )
        }
        return ProtonSrpProofs(
            clientEphemeral = proofs.copyOfRange(0, FIELD_LEN),
            clientProof = proofs.copyOfRange(FIELD_LEN, FIELD_LEN * 2),
            expectedServerProof = proofs.copyOfRange(FIELD_LEN * 2, FIELD_LEN * 3),
        )
    }

    override fun serverProofMatches(expected: ByteArray, received: ByteArray): Boolean =
        ProtonSrpNative.serverProofMatches(expected, received)

    private companion object {
        const val FIELD_LEN = 256
    }
}
