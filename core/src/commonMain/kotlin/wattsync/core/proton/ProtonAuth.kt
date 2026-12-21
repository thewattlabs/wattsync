package wattsync.core.proton

import wattsync.core.spi.BackendException

/**
 * The three values one SRP login produces: what the client sends, and the proof it expects back.
 *
 * `expectedServerProof` is what makes the exchange mutual — the server has to prove it knows the
 * same secret, which no ordinary password exchange asks of it.
 */
class ProtonSrpProofs(
    val clientEphemeral: ByteArray,
    val clientProof: ByteArray,
    val expectedServerProof: ByteArray,
)

/**
 * Proton's SRP-6a client half.
 *
 * The modulus is passed as it arrives from `/auth/info`, inside its OpenPGP clear-signed frame, so
 * the unwrapping lives with the arithmetic instead of in the API client. An implementation validates
 * the group before using it: a server that picks its own modulus could otherwise recover the
 * password from the proof.
 */
interface ProtonSrp {
    fun login(
        password: ByteArray,
        salt: ByteArray,
        signedModulus: ByteArray,
        serverEphemeral: ByteArray,
    ): ProtonSrpProofs

    fun serverProofMatches(expected: ByteArray, received: ByteArray): Boolean
}

/** Why a Proton login or refresh did not produce a session. */
enum class ProtonAuthFailure {
    /** The server refused the credentials or the session, and said so in its own words. */
    REJECTED,

    /** The server could not prove it knows the password, so the session is not trusted. */
    INVALID_SERVER_PROOF,

    /** The answer did not carry the fields a session needs. */
    MALFORMED_RESPONSE,

    /** The account uses an auth version whose password derivation this client does not implement. */
    UNSUPPORTED_AUTH_VERSION,

    /** The server proposed a group this client refuses: not the 2048-bit safe prime Proton publishes. */
    INVALID_GROUP,
}

class ProtonAuthException(
    message: String,
    val failure: ProtonAuthFailure,
    cause: Throwable? = null,
) : BackendException(message, cause)

/**
 * A signed-in Proton session.
 *
 * Deliberately not a data class: its default `toString` is the identity, so a token cannot reach a
 * log line by being interpolated into one.
 */
class ProtonSession(
    val userId: String,
    val uid: String,
    val accessToken: String,
    val refreshToken: String,
    val scope: String,
)

/**
 * The two calls that produce a session: a login and a renewal.
 *
 * The host that keeps a session for the SDK needs both, and needs them to be substitutable, because the
 * rules around them — when to renew, what to do when renewing fails, when to fall back to a fresh login —
 * are what has to be tested. [ProtonAuthClient] is the production implementation; it lives behind this
 * interface so those rules can be measured without a server or a native library.
 */
interface ProtonAuthenticator {
    suspend fun login(username: String, password: String, twoFactorCode: String? = null): ProtonSession

    suspend fun refresh(session: ProtonSession): ProtonSession
}
