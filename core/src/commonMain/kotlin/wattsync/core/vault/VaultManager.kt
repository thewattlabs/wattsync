package wattsync.core.vault

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.exists
import wattsync.core.spi.metadataOrNull

@OptIn(ExperimentalEncodingApi::class)
object VaultManager {

    private const val STAGING_SUFFIX = ".wattsync-staged"

    suspend fun create(backend: Backend, crypto: VaultCrypto, passphrase: String): Vault {
        if (backend.metadataOrNull(Vault.MASTERKEY_FILE_NAME) != null ||
            backend.metadataOrNull(Vault.VAULT_CONFIG_FILE_NAME) != null
        ) {
            throw BackendException(
                "a Cryptomator vault already exists at this location; refusing to overwrite its masterkey",
            )
        }
        if (backend.metadataOrNull(Vault.DATA_DIR) != null) {
            throw BackendException(
                "the target already contains a Cryptomator data directory; refusing to create a new vault over it",
            )
        }
        val result = crypto.createVault(passphrase)
        val vault = Vault(Base64.Default.decode(result.rawKey), crypto)
        backend.write("${Vault.MASTERKEY_FILE_NAME}$STAGING_SUFFIX", result.masterkeyFile.encodeToByteArray())
        backend.write("${Vault.VAULT_CONFIG_FILE_NAME}$STAGING_SUFFIX", result.vaultConfigFile.encodeToByteArray())
        backend.move("${Vault.MASTERKEY_FILE_NAME}$STAGING_SUFFIX", Vault.MASTERKEY_FILE_NAME)
        backend.move("${Vault.VAULT_CONFIG_FILE_NAME}$STAGING_SUFFIX", Vault.VAULT_CONFIG_FILE_NAME)
        backend.createDirectory(vault.dirPath(""))
        return vault
    }

    suspend fun unlock(backend: Backend, crypto: VaultCrypto, passphrase: String): Vault {
        val masterkeyFile = readRequired(backend, Vault.MASTERKEY_FILE_NAME)
        val vaultConfigFile = readRequired(backend, Vault.VAULT_CONFIG_FILE_NAME)
        val result = crypto.unlockVault(masterkeyFile, vaultConfigFile, passphrase)
        require(result.format == 8) { "Unsupported vault format: ${result.format}" }
        require(result.cipherCombo == "SIV_GCM") { "Unsupported cipher combo: ${result.cipherCombo}" }
        return Vault(Base64.Default.decode(result.rawKey), crypto, result.shorteningThreshold)
    }

    suspend fun resolve(
        backend: Backend,
        crypto: VaultCrypto,
        passphrase: String?,
        createIfMissing: Boolean,
    ): Vault {
        val vaultExists = backend.exists(Vault.MASTERKEY_FILE_NAME)
        return when {
            vaultExists -> unlock(
                backend,
                crypto,
                passphrase ?: throw BackendException("vault passphrase is not stored"),
            )
            createIfMissing -> create(
                backend,
                crypto,
                passphrase ?: throw BackendException("vault passphrase is required to create a vault"),
            )
            else -> throw NotFoundException(
                "no vault found at this location; enable 'create new vault' when adding the pair",
            )
        }
    }

    private suspend fun readRequired(backend: Backend, name: String): String =
        try {
            backend.read(name).decodeToString()
        } catch (e: NotFoundException) {
            throw BackendException("vault is incomplete: $name is missing", e)
        }
}
