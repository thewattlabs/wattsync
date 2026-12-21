package wattsync.app.proton

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import wattsync.core.proton.ProtonSession as ProtonAuthSession
import wattsync.core.secrets.SecretStore

/**
 * Where a Proton session is kept between runs.
 *
 * The SDK never stores a session, and re-signing in on every launch would mean keeping the password
 * around for that purpose alone — far worse than keeping the tokens it would otherwise mint. What is kept
 * is exactly the five values a renewal needs, never the password.
 */
interface ProtonSessionStore {
    suspend fun load(): ProtonAuthSession?

    suspend fun save(session: ProtonAuthSession)

    suspend fun clear()
}

/**
 * The session in the app's secret store, under one key.
 *
 * A stored session that cannot be read back is cleared rather than kept: an undecodable or half-written
 * blob would otherwise fail the same way on every launch, and the recovery is a fresh login, which is what
 * [clear] leaves the next call to do.
 *
 * Note that nothing here decides whether a stored session is still *valid*. It cannot: Proton issues no
 * expiry with the tokens, and a wrong guess would either refresh needlessly or trust a dead token. The
 * first 401 is the answer, and [SrpProtonSessionSource] is what reacts to it.
 */
class SecretStoreProtonSessionStore(
    private val secrets: SecretStore,
    private val key: String = DEFAULT_KEY,
) : ProtonSessionStore {

    private val json = Json {
        ignoreUnknownKeys = true
    }

    override suspend fun load(): ProtonAuthSession? {
        val stored = secrets.get(key) ?: return null
        val decoded = try {
            json.decodeFromString(StoredSession.serializer(), stored)
        } catch (e: IllegalArgumentException) {
            secrets.remove(key)
            return null
        }
        if (decoded.accessToken.isEmpty() || decoded.refreshToken.isEmpty()) {
            secrets.remove(key)
            return null
        }
        return ProtonAuthSession(
            userId = decoded.userId,
            uid = decoded.uid,
            accessToken = decoded.accessToken,
            refreshToken = decoded.refreshToken,
            scope = decoded.scope,
        )
    }

    override suspend fun save(session: ProtonAuthSession) {
        val stored = StoredSession(
            userId = session.userId,
            uid = session.uid,
            accessToken = session.accessToken,
            refreshToken = session.refreshToken,
            scope = session.scope,
        )
        secrets.put(key, json.encodeToString(StoredSession.serializer(), stored))
    }

    override suspend fun clear() {
        secrets.remove(key)
    }

    @Serializable
    private class StoredSession(
        @SerialName("userId") val userId: String,
        @SerialName("uid") val uid: String,
        @SerialName("accessToken") val accessToken: String,
        @SerialName("refreshToken") val refreshToken: String,
        @SerialName("scope") val scope: String,
    )

    companion object {
        const val DEFAULT_KEY = "proton.session"
    }
}
