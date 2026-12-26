package wattsync.app

import kotlinx.serialization.Serializable
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule
import wattsync.core.model.SftpAuthMode
import wattsync.core.model.SyncMode
import wattsync.core.sync.IntegrityDepth

enum class VaultMode {
    EXISTING,
    CREATE_NEW,
}

enum class CredentialKind {
    PASSWORD,
    PRIVATE_KEY,
    PRIVATE_KEY_PASSPHRASE,
    SESSION,
}

@Serializable
data class StoredEndpoint(
    val type: BackendType = BackendType.LOCAL,
    val location: String = "",
    val rootPath: String = "",
    val username: String? = null,
    /** The SMB workgroup or domain of the account, when it is a domain account. */
    val domain: String? = null,
    val port: Int = 22,
    val hostKeyFingerprint: String? = null,
    val authMode: SftpAuthMode = SftpAuthMode.PASSWORD,
)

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
    val enabled: Boolean = true,
    val allowMassDeletion: Boolean = false,
    val sourceVault: Boolean = false,
    val targetVault: Boolean = false,
    val vaultMode: VaultMode = VaultMode.EXISTING,
    val sourceEndpoint: StoredEndpoint? = null,
    val targetEndpoint: StoredEndpoint? = null,
    /**
     * The depth this pair was last verified at, or `null` for "not chosen yet".
     *
     * `null` preselects the cheapest depth that can actually detect damaged content on this pair, computed from the
     * backends' witnesses; a stored value is the user's own choice and is offered back unchanged.
     */
    val verifyDepth: IntegrityDepth? = null,
) {
    fun sourceConfig(): StoredEndpoint = sourceEndpoint ?: StoredEndpoint(
        type = BackendType.LOCAL,
        location = sourceTreeUri,
    )

    fun targetConfig(): StoredEndpoint = targetEndpoint ?: StoredEndpoint(
        type = BackendType.WEBDAV,
        location = targetUrl,
        username = username,
    )

    /**
     * Whether this pair has a schedule that will actually fire.
     *
     * A paused pair keeps everything it needs to start again: the schedule is stored, the credentials stay in the
     * Keystore and the sync state stays on disk, so resuming is a flag rather than a rebuild.
     */
    val scheduled: Boolean get() = enabled && schedule != null
}

class RunCredentials(
    val sourcePassword: String? = null,
    val targetPassword: String? = null,
    val sourcePrivateKey: String? = null,
    val targetPrivateKey: String? = null,
    val sourcePrivateKeyPassphrase: String? = null,
    val targetPrivateKeyPassphrase: String? = null,
    val sourceTwoFactorCode: String? = null,
    val targetTwoFactorCode: String? = null,
)

/**
 * What the pair editor produces, for a new pair or for an existing one.
 *
 * [id] is the difference: absent means create, present means replace that pair in place so its stored secrets and its
 * sync state keep applying to it.
 */
class AddPairRequest(
    val name: String,
    val source: StoredEndpoint,
    val target: StoredEndpoint,
    val deletionPolicy: DeletionPolicy,
    val mode: SyncMode,
    val conflictPolicy: ConflictPolicy,
    val schedule: Schedule?,
    val sourceVault: Boolean,
    val targetVault: Boolean,
    val vaultMode: VaultMode,
    val sourceVaultPassphrase: String?,
    val targetVaultPassphrase: String?,
    val allowMassDeletion: Boolean = false,
    val credentials: RunCredentials,
    val saveCredentials: Boolean,
    val enabled: Boolean = true,
    val id: String? = null,
)

fun vaultSecretKey(pairId: String, side: String) = "vault-passphrase:$pairId:$side"

fun credentialSecretKey(pairId: String, side: String, kind: CredentialKind) =
    "credential:$pairId:$side:${kind.name}"

fun secretKey(pairId: String) = "webdav-password:$pairId"

const val MIN_INTERVAL_MINUTES = 15L

/** The shortest check period offered or accepted: a daily pass over a full backup is a lot of reading already. */
const val MIN_VERIFY_INTERVAL_DAYS = 1L

fun intervalError(minutes: String): Int? {
    val value = minutes.trim().toLongOrNull() ?: return R.string.editor_interval_error
    return if (value < MIN_INTERVAL_MINUTES) R.string.editor_interval_error else null
}
