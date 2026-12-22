package wattsync.core.proton

/**
 * The credentials a Proton account is configured with.
 *
 * Kept apart from the session they produce, and apart from the store, because they are the one thing that is neither
 * renewable nor safe to keep: the password only ever travels into [ProtonAuthenticator.login] and the second factor only
 * with it.
 */
class ProtonLogin(
    val username: String,
    val password: String,
    val twoFactorCode: String? = null,
)
