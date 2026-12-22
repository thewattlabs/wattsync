package wattsync.core.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import wattsync.core.secrets.InMemorySecretStore

/**
 * The renewal rules, measured without a server: what the session source does with a stored session, a
 * refused renewal, and credentials that no longer work at all.
 */
class SrpProtonSessionSourceTest {

    private class FakeAuthenticator(
        private val onLogin: () -> ProtonSession,
        private val onRefresh: (ProtonSession) -> ProtonSession = { error("no renewal scripted") },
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
        ): ProtonSession {
            loginCalls++
            lastTwoFactorCode = twoFactorCode
            return onLogin()
        }

        override suspend fun refresh(session: ProtonSession): ProtonSession {
            refreshCalls++
            return onRefresh(session)
        }
    }

    private fun session(tag: String) = ProtonSession(
        userId = "user-$tag",
        uid = "uid-$tag",
        accessToken = "access-$tag",
        refreshToken = "refresh-$tag",
        scope = "full",
    )

    private fun refused(what: String) = ProtonAuthException(what, ProtonAuthFailure.REJECTED)

    private val login = ProtonLogin(username = "user@example.com", password = "abc123", twoFactorCode = "123456")

    private fun source(
        auth: ProtonAuthenticator,
        store: ProtonSessionStore = SecretStoreProtonSessionStore(InMemorySecretStore()),
    ) = SrpProtonSessionSource(auth, store, login)

    @Test
    fun theFirstRequestSignsInAndTheRestReuseIt() {
        val auth = FakeAuthenticator(onLogin = { session("first") })
        val source = source(auth)

        val first = runBlocking { source.current() }
        val second = runBlocking { source.current() }

        assertEquals(1, auth.loginCalls)
        assertEquals("user-first", first.userId)
        assertEquals("uid-first", first.uid)
        assertEquals("access-first", first.accessToken)
        assertEquals(first.uid, second.uid)
        assertEquals("123456", auth.lastTwoFactorCode)
    }

    @Test
    fun aStoredSessionIsTrustedWithoutSigningInAgain() {
        val store = SecretStoreProtonSessionStore(InMemorySecretStore())
        runBlocking { store.save(session("stored")) }
        val auth = FakeAuthenticator(onLogin = { session("fresh") })

        val current = runBlocking { source(auth, store).current() }

        assertEquals(0, auth.loginCalls)
        assertEquals("uid-stored", current.uid)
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
        assertEquals(1, sessions.map { it.uid }.distinct().size)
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

        val refreshed = runBlocking { source.refresh(session("old")) }

        assertEquals(1, auth.refreshCalls)
        assertEquals(0, auth.loginCalls)
        assertEquals("access-new", refreshed!!.accessToken)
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

        val refreshed = runBlocking { source(auth, store).refresh(session("stale")) }

        assertEquals(1, auth.refreshCalls)
        assertEquals(1, auth.loginCalls)
        assertEquals("uid-signed-in", refreshed!!.uid)
    }

    @Test
    fun whenNothingWorksTheAnswerIsNullAndTheStoredSessionIsForgotten() {
        val store = SecretStoreProtonSessionStore(InMemorySecretStore())
        runBlocking { store.save(session("stale")) }
        val auth = FakeAuthenticator(
            onLogin = { throw refused("the password changed") },
            onRefresh = { throw refused("the refresh token was revoked") },
        )

        val refreshed = runBlocking { source(auth, store).refresh(session("stale")) }

        assertNull(refreshed)
        assertNull(runBlocking { store.load() })
    }

    @Test
    fun afterARefusedRenewalTheNextRunSignsInFresh() {
        val store = SecretStoreProtonSessionStore(InMemorySecretStore())
        runBlocking { store.save(session("stale")) }
        var passwordWorks = false
        val auth = FakeAuthenticator(
            onLogin = {
                if (passwordWorks) session("signed-in") else throw refused("the password changed")
            },
            onRefresh = { throw refused("the refresh token was revoked") },
        )
        val source = source(auth, store)

        assertNull(runBlocking { source.refresh(session("stale")) })
        assertNull(runBlocking { store.load() })

        passwordWorks = true
        val signedIn = runBlocking { source.current() }

        assertEquals("uid-signed-in", signedIn.uid)
        assertEquals(2, auth.loginCalls)
        assertEquals("uid-signed-in", runBlocking { store.load() }!!.uid)
    }

    @Test
    fun withoutAStoredSessionTheSessionTheCallerHoldsIsRenewed() {
        val store = SecretStoreProtonSessionStore(InMemorySecretStore())
        val auth = FakeAuthenticator(
            onLogin = { error("a renewal should have been enough") },
            onRefresh = { session("renewed") },
        )

        val refreshed = runBlocking { source(auth, store).refresh(session("expired")) }

        assertEquals(1, auth.refreshCalls, "the caller's own session is the one to renew")
        assertEquals(0, auth.loginCalls)
        assertEquals("uid-renewed", refreshed!!.uid)
        assertEquals("uid-renewed", runBlocking { store.load() }!!.uid, "and the renewal is kept")
    }

    @Test
    fun withoutAStoredSessionARefusedRenewalStillSignsIn() {
        val auth = FakeAuthenticator(
            onLogin = { session("signed-in") },
            onRefresh = { throw refused("the refresh token was revoked") },
        )

        val refreshed = runBlocking { source(auth).refresh(session("expired")) }

        assertEquals(1, auth.refreshCalls)
        assertEquals(1, auth.loginCalls)
        assertEquals("uid-signed-in", refreshed!!.uid)
    }

    @Test
    fun requestsRefusedTogetherRenewOnce() {
        val store = SecretStoreProtonSessionStore(InMemorySecretStore())
        runBlocking { store.save(session("old")) }
        val auth = FakeAuthenticator(
            onLogin = { error("a renewal should have been enough") },
            onRefresh = { session("new") },
        )
        val source = source(auth, store)
        val expired = session("old")

        val renewed = runBlocking {
            coroutineScope {
                (1..4).map { async { source.refresh(expired) } }.awaitAll()
            }
        }

        assertEquals(1, auth.refreshCalls, "one expired session is one renewal, however many requests saw it")
        assertEquals(listOf("uid-new"), renewed.map { it!!.uid }.distinct())
        assertEquals("uid-new", runBlocking { store.load() }!!.uid)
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
