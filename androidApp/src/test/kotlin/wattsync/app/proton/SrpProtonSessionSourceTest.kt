package wattsync.app.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import wattsync.core.proton.ProtonAuthException
import wattsync.core.proton.ProtonAuthFailure
import wattsync.core.proton.ProtonAuthenticator
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonSession as ProtonAuthSession
import wattsync.core.secrets.InMemorySecretStore

/**
 * The renewal rules, measured without a server: what the session source does with a stored session, a
 * refused renewal, and credentials that no longer work at all.
 */
class SrpProtonSessionSourceTest {

    private class FakeAuthenticator(
        private val onLogin: () -> ProtonAuthSession,
        private val onRefresh: (ProtonAuthSession) -> ProtonAuthSession = { error("no renewal scripted") },
    ) : ProtonAuthenticator {
        var loginCalls = 0
            private set
        var refreshCalls = 0
            private set
        var lastTwoFactorCode: String? = null
            private set

        override suspend fun login(
            username: String,
            password: String,
            twoFactorCode: String?,
        ): ProtonAuthSession {
            loginCalls++
            lastTwoFactorCode = twoFactorCode
            return onLogin()
        }

        override suspend fun refresh(session: ProtonAuthSession): ProtonAuthSession {
            refreshCalls++
            return onRefresh(session)
        }
    }

    private fun session(tag: String) = ProtonAuthSession(
        userId = "user-$tag",
        uid = "uid-$tag",
        accessToken = "access-$tag",
        refreshToken = "refresh-$tag",
        scope = "full",
    )

    private fun refused(what: String) = ProtonAuthException(what, ProtonAuthFailure.REJECTED)

    private val IDENTITY = ProtonIdentity(semver = "1.2.3", buildSuffix = "abc123f")

    private val login = ProtonLogin(username = "user@example.com", password = "abc123", twoFactorCode = "123456")

    private fun source(
        auth: ProtonAuthenticator,
        store: ProtonSessionStore = SecretStoreProtonSessionStore(InMemorySecretStore()),
    ) = SrpProtonSessionSource(auth, store, login, IDENTITY)

    @Test
    fun theFirstRequestSignsInAndTheRestReuseIt() {
        val auth = FakeAuthenticator(onLogin = { session("first") })
        val source = source(auth)

        val first = runBlocking { source.current() }
        val second = runBlocking { source.current() }

        assertEquals(1, auth.loginCalls)
        assertEquals("user-first", first.userId)
        assertEquals("uid-first", first.headers.getValue("x-pm-uid"))
        assertEquals("Bearer access-first", first.headers.getValue("Authorization"))
        assertEquals(first.headers, second.headers)
        assertEquals("123456", auth.lastTwoFactorCode)
    }

    @Test
    fun aStoredSessionIsTrustedWithoutSigningInAgain() {
        val store = SecretStoreProtonSessionStore(InMemorySecretStore())
        runBlocking { store.save(session("stored")) }
        val auth = FakeAuthenticator(onLogin = { session("fresh") })

        val current = runBlocking { source(auth, store).current() }

        assertEquals(0, auth.loginCalls)
        assertEquals("uid-stored", current.headers.getValue("x-pm-uid"))
    }

    @Test
    fun concurrentRequestsShareOneLogin() {
        val auth = FakeAuthenticator(onLogin = { session("shared") })
        val source = source(auth)

        val sessions = runBlocking {
            coroutineScope {
                (1..8).map { async { source.current() } }.awaitAll()
            }
        }

        assertEquals(1, auth.loginCalls)
        assertEquals(1, sessions.map { it.headers.getValue("x-pm-uid") }.distinct().size)
    }

    @Test
    fun aRejectionRenewsOnceAndTheRenewedSessionIsPersisted() {
        val store = SecretStoreProtonSessionStore(InMemorySecretStore())
        runBlocking { store.save(session("old")) }
        val auth = FakeAuthenticator(
            onLogin = { error("a renewal should have been enough") },
            onRefresh = { session("new") },
        )
        val source = source(auth, store)

        val refreshed = runBlocking { source.refresh() }

        assertEquals(1, auth.refreshCalls)
        assertEquals(0, auth.loginCalls)
        assertEquals("Bearer access-new", refreshed!!.headers.getValue("Authorization"))
        assertEquals("uid-new", runBlocking { store.load() }!!.uid)
    }

    @Test
    fun aRefusedRenewalFallsBackToAFreshLogin() {
        val store = SecretStoreProtonSessionStore(InMemorySecretStore())
        runBlocking { store.save(session("stale")) }
        val auth = FakeAuthenticator(
            onLogin = { session("signed-in") },
            onRefresh = { throw refused("the refresh token was revoked") },
        )

        val refreshed = runBlocking { source(auth, store).refresh() }

        assertEquals(1, auth.refreshCalls)
        assertEquals(1, auth.loginCalls)
        assertEquals("uid-signed-in", refreshed!!.headers.getValue("x-pm-uid"))
    }

    @Test
    fun whenNothingWorksTheAnswerIsNullAndTheStoredSessionIsForgotten() {
        val store = SecretStoreProtonSessionStore(InMemorySecretStore())
        runBlocking { store.save(session("stale")) }
        val auth = FakeAuthenticator(
            onLogin = { throw refused("the password changed") },
            onRefresh = { throw refused("the refresh token was revoked") },
        )

        val refreshed = runBlocking { source(auth, store).refresh() }

        assertNull(refreshed)
        assertNull(runBlocking { store.load() })
    }

    @Test
    fun withoutAStoredSessionARefreshStillTriesToSignIn() {
        val auth = FakeAuthenticator(onLogin = { session("signed-in") })

        val refreshed = runBlocking { source(auth).refresh() }

        assertEquals(1, auth.loginCalls)
        assertEquals(0, auth.refreshCalls)
        assertEquals("uid-signed-in", refreshed!!.headers.getValue("x-pm-uid"))
    }

    @Test
    fun aLoginThatProtonRefusesSurfacesRatherThanBeingSwallowed() {
        val auth = FakeAuthenticator(onLogin = { throw refused("wrong password") })
        val source = source(auth)

        val failure = assertFailsWith<ProtonAuthException> { runBlocking { source.current() } }

        assertEquals(ProtonAuthFailure.REJECTED, failure.failure)
        assertEquals(1, auth.loginCalls)
    }
}
