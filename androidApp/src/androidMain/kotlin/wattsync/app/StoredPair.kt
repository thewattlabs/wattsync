package wattsync.app

import kotlinx.serialization.Serializable
import wattsync.core.model.DeletionPolicy

@Serializable
data class StoredPair(
    val id: String,
    val name: String,
    val sourceTreeUri: String,
    val targetUrl: String,
    val username: String?,
    val deletionPolicy: DeletionPolicy,
)
