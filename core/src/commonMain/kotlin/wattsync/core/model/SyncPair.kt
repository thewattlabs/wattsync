package wattsync.core.model

import kotlin.time.Instant
import kotlinx.serialization.Serializable

data class EndpointRef(
    val backendType: BackendType,
    val backendId: String,
    val rootPath: String,
    val encryption: SideEncryption,
    val vaultId: String? = null,
)

@Serializable
data class Schedule(
    val intervalMinutes: Long,
    val requireUnmeteredNetwork: Boolean = true,
    val requireCharging: Boolean = false,
)

data class SyncPair(
    val id: String,
    val name: String,
    val source: EndpointRef,
    val target: EndpointRef,
    val mode: SyncMode,
    val conflictPolicy: ConflictPolicy,
    val deletionPolicy: DeletionPolicy,
    val passphraseHandling: PassphraseHandling,
    val schedule: Schedule?,
    val enabled: Boolean = true,
    val allowMassDeletion: Boolean = false,
    val exclusions: List<String> = emptyList(),
    val createdAt: Instant,
)
