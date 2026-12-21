package wattsync.app.proton

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import wattsync.core.proton.ProtonAuthException
import wattsync.core.proton.ProtonAuthenticator
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonSession as ProtonAuthSession

/** The credentials a pair is configured with. Kept apart from the session it produces. */
class ProtonLogin(
    val username: String,
    val password: String,
    val twoFactorCode: String? = null,
)

/**
 * A Proton session for the SDK, kept alive across requests and across launches.
 *
 * The SDK asks [current] once per request and hands back a 401 when the session has expired, which is the
 * only signal this class gets — the SDK never refreshes anything itself, by design. So:
 *
 * - [current] answers from memory, then from the store, then by signing in. A pair that has been signed in
 *   before therefore survives a restart without keeping the password around for it.
 * - [refresh] renews with the refresh token; when Proton refuses that, it falls back to one fresh login,
 *   because a revoked refresh token is recoverable with credentials the pair still holds.
 * - When neither works, [refresh] answers `null` and forgets the stored session. `null` ends the retry in
 *   `ProtonRequestPolicy` instead of looping, and forgetting means the next launch signs in afresh rather
 *   than replaying a token Proton has already rejected.
 *
 * Every path takes one lock: concurrent uploads share a single session, so two request threads hitting an
 * expired session must not mint two logins or interleave writes to the store.
 */
class SrpProtonSessionSource(
    private val auth: ProtonAuthenticator,
    private val store: ProtonSessionStore,
    private val login: ProtonLogin,
    private val identity: ProtonIdentity,
) : ProtonSessionSource, ProtonCoreSessionSource {

    private val mutex = Mutex()
    private var cached: ProtonAuthSession? = null

    /** Throws [ProtonAuthException] when no session can be had at all: without one, the SDK cannot work. */
    override suspend fun current(): ProtonSession = ProtonSession.of(session(), identity)

    override suspend fun refresh(): ProtonSession? = mutex.withLock {
        val existing = cached ?: store.load()
        val renewed = existing?.let { refresh(it) } ?: signIn()
        if (renewed == null) {
            cached = null
            store.clear()
            return@withLock null
        }
        remember(renewed)
        ProtonSession.of(renewed, identity)
    }

    override suspend fun coreSession(): ProtonAuthSession = session()

    private suspend fun session(): ProtonAuthSession = mutex.withLock {
        cached?.let { return@withLock it }
        store.load()?.let { stored ->
            cached = stored
            return@withLock stored
        }
        val signedIn = auth.login(login.username, login.password, login.twoFactorCode)
        remember(signedIn)
        signedIn
    }

    private suspend fun refresh(session: ProtonAuthSession): ProtonAuthSession? =
        try {
            auth.refresh(session)
        } catch (e: ProtonAuthException) {
            // A refused renewal is not the end: the credentials may still work, and a fresh login is the
            // only way to find out. Anything thrown here is that answer.
            signIn()
        }

    private suspend fun signIn(): ProtonAuthSession? =
        try {
            auth.login(login.username, login.password, login.twoFactorCode)
        } catch (e: ProtonAuthException) {
            null
        }

    private suspend fun remember(session: ProtonAuthSession) {
        cached = session
        store.save(session)
    }
}
