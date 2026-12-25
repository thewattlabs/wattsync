package wattsync.core.vault

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.exists
import wattsync.core.spi.metadataOrNull

/**
 * Creating, opening and repairing a vault, in an order that survives being killed part-way.
 *
 * The one rule the whole file is built around: `masterkey.cryptomator` is the last thing a create
 * promotes, because its presence is what [resolve] reads as "a vault is here". Everything a create
 * writes before it is either a staging file (invisible to [resolve], and cleaned up on the next
 * attempt) or an orphan `vault.cryptomator` that cannot be opened by anyone and is replaced. A
 * create that stops after the masterkey is promoted leaves a vault whose root directory is missing,
 * which [resolve] finishes rather than refusing — the state is repairable, so it is repaired.
 */
@OptIn(ExperimentalEncodingApi::class)
object VaultManager {

    private const val STAGING_SUFFIX = ".wattsync-staged"
    private const val MASTERKEY_STAGED = Vault.MASTERKEY_FILE_NAME + STAGING_SUFFIX
    private const val VAULT_CONFIG_STAGED = Vault.VAULT_CONFIG_FILE_NAME + STAGING_SUFFIX

    suspend fun create(backend: Backend, crypto: VaultCrypto, passphrase: String): Vault {
        removeStagingLeftovers(backend)
        if (backend.metadataOrNull(Vault.MASTERKEY_FILE_NAME) != null) {
            throw BackendException(
                "a Cryptomator vault already exists at this location; refusing to overwrite its masterkey",
            )
        }
        if (backend.metadataOrNull(Vault.DATA_DIR) != null) {
            throw BackendException(
                "the target already contains a Cryptomator data directory; refusing to create a new vault over it",
            )
        }
        if (backend.metadataOrNull(Vault.VAULT_CONFIG_FILE_NAME) != null) {
            backend.delete(Vault.VAULT_CONFIG_FILE_NAME, recursive = false)
        }
        val result = crypto.createVault(passphrase)
        val vault = Vault(Base64.Default.decode(result.rawKey), crypto)
        backend.write(MASTERKEY_STAGED, result.masterkeyFile.encodeToByteArray())
        backend.write(VAULT_CONFIG_STAGED, result.vaultConfigFile.encodeToByteArray())
        backend.move(VAULT_CONFIG_STAGED, Vault.VAULT_CONFIG_FILE_NAME)
        backend.move(MASTERKEY_STAGED, Vault.MASTERKEY_FILE_NAME)
        backend.createDirectory(vault.dirPath(""))
        return vault
    }

    suspend fun unlock(backend: Backend, crypto: VaultCrypto, passphrase: String): Vault {
        val masterkeyFile = readRequired(backend, Vault.MASTERKEY_FILE_NAME)
        val vaultConfigFile = readRequired(backend, Vault.VAULT_CONFIG_FILE_NAME)
        val result = try {
            crypto.unlockVault(masterkeyFile, vaultConfigFile, passphrase)
        } catch (e: BackendException) {
            throw VaultUnlockException("the vault passphrase does not unlock this vault", e)
        }
        require(result.format == 8) { "Unsupported vault format: ${result.format}" }
        require(result.cipherCombo == "SIV_GCM") { "Unsupported cipher combo: ${result.cipherCombo}" }
        return Vault(Base64.Default.decode(result.rawKey), crypto, result.shorteningThreshold)
    }

    /**
     * Opens the vault at this location, creating one when [createIfMissing] says it should exist.
     *
     * [repair] is the run-versus-browse switch, and the only thing that decides whether this may
     * change the far side: a run passes it, browsing does not. It allows an unfinished create to be
     * completed, since completing one means writing the directory the previous attempt never got to
     * — and a browse must never write, because a browse that repaired a vault would write a
     * masterkey because a user looked at a screen.
     */
    suspend fun resolve(
        backend: Backend,
        crypto: VaultCrypto,
        passphrase: String?,
        createIfMissing: Boolean,
        repair: Boolean = false,
    ): Vault {
        if (!backend.exists(Vault.MASTERKEY_FILE_NAME)) {
            if (!createIfMissing) {
                throw NotFoundException(
                    "no vault found at this location; enable 'create new vault' when adding the pair",
                )
            }
            return create(
                backend,
                crypto,
                passphrase ?: throw BackendException("vault passphrase is required to create a vault"),
            )
        }
        val vault = unlock(
            backend,
            crypto,
            passphrase ?: throw BackendException("vault passphrase is not stored"),
        )
        if (repair) finishInterruptedCreate(backend, vault)
        return vault
    }

    /**
     * A create that stopped after promoting the masterkey left the vault's root directory unwritten.
     * The masterkey is the only thing a create cannot regenerate, so this is the one state worth
     * finishing silently — and finishing it needs nothing but the directory the last attempt owed.
     */
    private suspend fun finishInterruptedCreate(backend: Backend, vault: Vault) {
        val root = vault.dirPath("")
        if (backend.metadataOrNull(root) == null) {
            backend.createDirectory(root)
        }
    }

    /**
     * Staging files are ours by name and are never a vault anyone can open. Deleting an absent path
     * is a no-op, so this needs no listing — which matters, because create runs on an empty location
     * and a recursive listing of a large one would be the expensive part of it.
     */
    private suspend fun removeStagingLeftovers(backend: Backend) {
        backend.delete(MASTERKEY_STAGED, recursive = false)
        backend.delete(VAULT_CONFIG_STAGED, recursive = false)
    }

    private suspend fun readRequired(backend: Backend, name: String): String =
        try {
            backend.read(name).decodeToString()
        } catch (e: NotFoundException) {
            throw BackendException("vault is incomplete: $name is missing", e)
        }
}
