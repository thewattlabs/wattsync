package wattsync.core.state

import java.io.File
import kotlinx.serialization.json.Json
import wattsync.core.model.BackendPreset
import wattsync.core.persist.writeAtomically

class FileBackendPresetStore(private val file: File) : BackendPresetStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var cache: MutableList<BackendPreset>? = null

    override suspend fun all(): List<BackendPreset> = synchronized(lock) {
        loadLocked().sortedBy { it.name.lowercase() }
    }

    override suspend fun put(preset: BackendPreset) {
        synchronized(lock) {
            val presets = loadLocked()
            presets.removeAll { it.id == preset.id }
            presets.add(preset)
            saveLocked()
        }
    }

    override suspend fun remove(id: String) {
        synchronized(lock) {
            if (!loadLocked().removeAll { it.id == id }) return
            saveLocked()
        }
    }

    private fun loadLocked(): MutableList<BackendPreset> {
        if (cache == null) {
            cache = if (file.exists()) {
                try {
                    json.decodeFromString(BackendPresetFile.serializer(), file.readText())
                        .presets.toMutableList()
                } catch (e: Exception) {
                    mutableListOf()
                }
            } else {
                mutableListOf()
            }
        }
        return cache!!
    }

    private fun saveLocked() {
        val snapshot = BackendPresetFile(cache!!.toList())
        writeAtomically(file, json.encodeToString(BackendPresetFile.serializer(), snapshot))
    }
}
