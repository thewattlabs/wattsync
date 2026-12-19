package wattsync.app

import kotlinx.serialization.Serializable
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule
import wattsync.core.model.SyncMode

enum class VaultMode {
    EXISTING,
    CREATE_NEW,
}

@Serializable
enum class SftpAuthMode {
    PASSWORD,
    PRIVATE_KEY,
}

enum class CredentialKind {
    PASSWORD,
    PRIVATE_KEY,
    PRIVATE_KEY_PASSPHRASE,
}

@Serializable
data class StoredEndpoint(
    val type: BackendType = BackendType.LOCAL,
    val location: String = "",
    val rootPath: String = "",
    val username: String? = null,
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
    val allowMassDeletion: Boolean = false,
    val sourceVault: Boolean = false,
    val targetVault: Boolean = false,
    val vaultMode: VaultMode = VaultMode.EXISTING,
    val sourceEndpoint: StoredEndpoint? = null,
    val targetEndpoint: StoredEndpoint? = null,
    val exclusions: List<String> = emptyList(),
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
    val exclusions: List<String> = emptyList(),
    val credentials: RunCredentials,
    val saveCredentials: Boolean,
)

fun vaultSecretKey(pairId: String, side: String) = "vault-passphrase:$pairId:$side"

fun credentialSecretKey(pairId: String, side: String, kind: CredentialKind) =
    "credential:$pairId:$side:${kind.name}"

fun secretKey(pairId: String) = "webdav-password:$pairId"
