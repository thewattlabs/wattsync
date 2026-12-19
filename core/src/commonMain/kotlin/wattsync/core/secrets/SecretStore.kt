package wattsync.core.secrets

interface SecretStore {
    suspend fun put(key: String, value: String)

    suspend fun get(key: String): String?

    suspend fun remove(key: String)
}

class InMemorySecretStore : SecretStore {
    private val secrets = mutableMapOf<String, String>()

    override suspend fun put(key: String, value: String) {
        secrets[key] = value
    }

    override suspend fun get(key: String): String? = secrets[key]

    override suspend fun remove(key: String) {
        secrets.remove(key)
    }
}
