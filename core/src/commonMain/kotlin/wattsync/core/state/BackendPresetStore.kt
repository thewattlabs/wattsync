package wattsync.core.state

import kotlinx.serialization.Serializable
import wattsync.core.model.BackendPreset

@Serializable
data class BackendPresetFile(
    val presets: List<BackendPreset> = emptyList(),
)

interface BackendPresetStore {
    suspend fun all(): List<BackendPreset>

    suspend fun put(preset: BackendPreset)

    suspend fun remove(id: String)
}

class InMemoryBackendPresetStore : BackendPresetStore {
    private val presets = mutableListOf<BackendPreset>()

    override suspend fun all(): List<BackendPreset> = presets.sortedBy { it.name.lowercase() }

    override suspend fun put(preset: BackendPreset) {
        presets.removeAll { it.id == preset.id }
        presets.add(preset)
    }

    override suspend fun remove(id: String) {
        presets.removeAll { it.id == id }
    }
}
