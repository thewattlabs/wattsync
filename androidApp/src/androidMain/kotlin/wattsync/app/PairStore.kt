package wattsync.app

import android.content.Context
import kotlinx.serialization.json.Json

class PairStore(context: Context) {
    private val prefs = context.getSharedPreferences("pairs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    /** Set by [load] when the saved list could not be read; the raw data is kept, never deleted. */
    var lastError: String? = null
        private set

    fun load(): List<StoredPair> {
        lastError = null
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            json.decodeFromString(ListSerializer, raw)
        } catch (e: Exception) {
            keepUnreadable(raw, e)
            emptyList()
        }
    }

    fun save(pairs: List<StoredPair>) {
        prefs.edit().putString(KEY, json.encodeToString(ListSerializer, pairs)).apply()
    }

    /**
     * A pair list that cannot be parsed is moved aside instead of being replaced by the next save,
     * so a corrupted file is recoverable by hand and the user is told what happened.
     */
    private fun keepUnreadable(raw: String, failure: Exception) {
        prefs.edit().putString(UNREADABLE_KEY, raw).apply()
        lastError = "The saved sync pairs could not be read (${failure.message ?: "invalid JSON"}). " +
            "The original data was kept under \"$UNREADABLE_KEY\" instead of being deleted; re-add " +
            "your pairs if the list is empty."
    }

    companion object {
        private const val KEY = "pairs"
        const val UNREADABLE_KEY = "pairs.unreadable"
        private val ListSerializer = kotlinx.serialization.builtins.ListSerializer(StoredPair.serializer())
    }
}
