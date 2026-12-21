package wattsync.app.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import wattsync.core.proton.ProtonSession as ProtonAuthSession
import wattsync.core.secrets.InMemorySecretStore

/** What the store keeps, and what it refuses to keep. */
class ProtonSessionStoreTest {

    private val secrets = InMemorySecretStore()
    private val store = SecretStoreProtonSessionStore(secrets)

    private fun session(userId: String = "user-1", uid: String = "uid-1") = ProtonAuthSession(
        userId = userId,
        uid = uid,
        accessToken = "access-$uid",
        refreshToken = "refresh-$uid",
        scope = "full",
    )

    @Test
    fun aSavedSessionComesBackIntact() {
        runBlocking { store.save(session()) }

        val loaded = runBlocking { store.load() }!!

        assertEquals("user-1", loaded.userId)
        assertEquals("uid-1", loaded.uid)
        assertEquals("access-uid-1", loaded.accessToken)
        assertEquals("refresh-uid-1", loaded.refreshToken)
        assertEquals("full", loaded.scope)
    }

    @Test
    fun clearingRemovesItAndAnEmptyStoreAnswersNull() {
        assertNull(runBlocking { store.load() })

        runBlocking { store.save(session()) }
        runBlocking { store.clear() }

        assertNull(runBlocking { store.load() })
    }

    @Test
    fun somethingThatIsNotASessionIsDroppedRatherThanFailingEveryLaunch() {
        runBlocking { secrets.put(SecretStoreProtonSessionStore.DEFAULT_KEY, "not json at all") }

        assertNull(runBlocking { store.load() })
        assertNull(runBlocking { secrets.get(SecretStoreProtonSessionStore.DEFAULT_KEY) })
    }

    @Test
    fun aSessionWithoutARefreshTokenCannotBeRenewedSoItIsNotKept() {
        runBlocking {
            secrets.put(
                SecretStoreProtonSessionStore.DEFAULT_KEY,
                """{"userId":"user-1","uid":"uid-1","accessToken":"access-1","refreshToken":"","scope":"full"}""",
            )
        }

        assertNull(runBlocking { store.load() })
        assertNull(runBlocking { secrets.get(SecretStoreProtonSessionStore.DEFAULT_KEY) })
    }

    @Test
    fun eachPairCanKeepItsSessionUnderItsOwnKey() {
        val first = SecretStoreProtonSessionStore(secrets, "proton.session.1")
        val second = SecretStoreProtonSessionStore(secrets, "proton.session.2")

        runBlocking {
            first.save(session(userId = "user-1", uid = "uid-1"))
            second.save(session(userId = "user-2", uid = "uid-2"))
        }

        assertEquals("uid-1", runBlocking { first.load() }!!.uid)
        assertEquals("uid-2", runBlocking { second.load() }!!.uid)
        runBlocking { first.clear() }
        assertEquals("uid-2", runBlocking { second.load() }!!.uid)
    }
}
