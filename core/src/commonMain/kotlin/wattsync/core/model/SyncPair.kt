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
    /**
     * How often an integrity check runs on its own, or `null` for never.
     *
     * `null` is the default because a periodic deep read is a decision: at `FULL` it re-reads every byte this app ever
     * wrote, which on a metered connection is a bill. The check runs inside the pair's schedule and under the same
     * network and charging rules, so a pair that is not scheduled has no place to put one.
     */
    val verifyIntervalDays: Long? = null,
)

data class SyncPair(
    val id: String,
    val name: String,
    val source: EndpointRef,
    val target: EndpointRef,
    val mode: SyncMode,
    val conflictPolicy: ConflictPolicy,
    val deletionPolicy: DeletionPolicy,
    val schedule: Schedule?,
    val enabled: Boolean = true,
    val allowMassDeletion: Boolean = false,
    val createdAt: Instant,
)
