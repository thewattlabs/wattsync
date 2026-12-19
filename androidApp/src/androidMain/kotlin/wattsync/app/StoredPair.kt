package wattsync.app

import kotlinx.serialization.Serializable
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule
import wattsync.core.model.SyncMode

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
)
