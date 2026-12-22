package wattsync.app.proton

import wattsync.core.proton.ProtonAuthException
import wattsync.core.proton.ProtonAuthenticator
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonLogin
import wattsync.core.proton.ProtonSession as ProtonAuthSession
import wattsync.core.proton.ProtonSessionStore
import wattsync.core.proton.SrpProtonSessionSource as CoreSessionSource

/**
 * The session the SDK is given, taken from the one core keeps.
 *
 * Renewal, storage and the fallback from a refused renewal to a fresh login all belong to
 * [CoreSessionSource]; nothing is decided here. What is left is the only thing this host has that core
 * does not: [ProtonSession.of], which turns a session into the uid-and-headers pair the SDK's
 * `ClientHost` asks for, and which needs this build's [ProtonIdentity] to do it.
 *
 * The two interfaces stay apart for the same reason they always were: the SDK's session carries only
 * what its own requests need, while [coreSession] hands a caller the token itself, for the Core API
 * calls this host makes on its own behalf.
 */
class SrpProtonSessionSource(
    auth: ProtonAuthenticator,
    store: ProtonSessionStore,
    login: ProtonLogin,
    private val identity: ProtonIdentity,
) : ProtonSessionSource, ProtonCoreSessionSource {

    private val source = CoreSessionSource(auth, store, login)

    override suspend fun current(): ProtonSession = ProtonSession.of(source.current(), identity)

    override suspend fun refresh(): ProtonSession? = try {
        source.refresh(source.current())?.let { ProtonSession.of(it, identity) }
    } catch (e: ProtonAuthException) {
        null
    }

    override suspend fun coreSession(): ProtonAuthSession = source.current()
}
