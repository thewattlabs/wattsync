package wattsync.core.proton

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A Proton session, kept alive across requests and across launches.
 *
 * Proton answers `401` when the session has expired, and that is the only signal this class gets — nothing refreshes
 * anything on its own. So:
 *
 * - [current] answers from memory, then from the store, then by signing in. An account that has been signed in before
 *   therefore survives a restart without keeping the password around for it.
 * - [refresh] renews with the refresh token; when Proton refuses that, it falls back to one fresh login, because a
 *   revoked refresh token is recoverable with credentials the account still holds. It renews at most once for one
 *   expired session: the session that was refused travels in, so a second caller that lost the race is answered with
 *   the renewal already made instead of spending the same refresh token again.
 * - When neither works, [refresh] answers `null` and forgets the stored session. `null` ends the retry instead of
 *   looping, and forgetting means the next launch signs in afresh rather than replaying a token Proton has already
 *   rejected.
 *
 * Every path takes one lock: concurrent transfers share a single session, so two of them hitting an expired session must
 * not mint two logins, renew twice, or interleave writes to the store.
 */
class SrpProtonSessionSource(
    private val auth: ProtonAuthenticator,
    private val store: ProtonSessionStore,
    private val login: ProtonLogin,
) : ProtonSessionSource {

    private val mutex = Mutex()
    private var cached: ProtonSession? = null

    /** Throws [ProtonAuthException] when no session can be had at all: without one, nothing can be sent. */
    override suspend fun current(): ProtonSession = session()

    override suspend fun refresh(expired: ProtonSession): ProtonSession? = mutex.withLock {
        val known = cached ?: store.load()
        if (known != null && known.accessToken != expired.accessToken) {
            cached = known
            return@withLock known
        }
        val renewed = renew(known ?: expired)
        if (renewed == null) {
            cached = null
            store.clear()
            return@withLock null
        }
        remember(renewed)
        renewed
    }

    private suspend fun session(): ProtonSession = mutex.withLock {
        cached?.let { return@withLock it }
        store.load()?.let { stored ->
            cached = stored
            return@withLock stored
        }
        val signedIn = auth.login(login.username, login.password, login.twoFactorCode)
        remember(signedIn)
        signedIn
    }

    private suspend fun renew(session: ProtonSession): ProtonSession? =
        try {
            auth.refresh(session)
        } catch (e: ProtonAuthException) {
            signIn()
        }

    private suspend fun signIn(): ProtonSession? =
        try {
            auth.login(login.username, login.password, login.twoFactorCode)
        } catch (e: ProtonAuthException) {
            null
        }

    private suspend fun remember(session: ProtonSession) {
        cached = session
        store.save(session)
    }
}
