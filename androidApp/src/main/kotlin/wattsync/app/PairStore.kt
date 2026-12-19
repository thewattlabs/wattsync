package wattsync.app

import android.content.Context
import kotlinx.serialization.json.Json

class PairStore(context: Context) {
    private val prefs = context.getSharedPreferences("pairs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): List<StoredPair> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            json.decodeFromString(ListSerializer, raw)
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(pairs: List<StoredPair>) {
        prefs.edit().putString(KEY, json.encodeToString(ListSerializer, pairs)).apply()
    }

    companion object {
        private const val KEY = "pairs"
        private val ListSerializer = kotlinx.serialization.builtins.ListSerializer(StoredPair.serializer())
    }
}
