package wattsync.app

import kotlinx.serialization.Serializable
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule
import wattsync.core.model.SyncMode

enum class VaultMode {
    EXISTING,
    CREATE_NEW,
}

@Serializable
data class StoredPair(
    val id: String,
    val name: String,
    val sourceTreeUri: String,
    val targetUrl: String,
    val username: String?,
    val deletionPolicy: DeletionPolicy,
    val mode: SyncMode = SyncMode.BACKUP,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.SOURCE_WINS,
    val schedule: Schedule? = null,
    val sourceVault: Boolean = false,
    val targetVault: Boolean = false,
    val vaultMode: VaultMode = VaultMode.EXISTING,
)

fun vaultSecretKey(pairId: String, side: String) = "vault-passphrase:$pairId:$side"
