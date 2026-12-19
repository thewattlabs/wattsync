package wattsync.core.vault

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.exists

@OptIn(ExperimentalEncodingApi::class)
object VaultManager {

    suspend fun create(backend: Backend, crypto: VaultCrypto, passphrase: String): Vault {
        val result = crypto.createVault(passphrase)
        backend.write(Vault.MASTERKEY_FILE_NAME, result.masterkeyFile.encodeToByteArray())
        backend.write(Vault.VAULT_CONFIG_FILE_NAME, result.vaultConfigFile.encodeToByteArray())
        val vault = Vault(Base64.Default.decode(result.rawKey), crypto)
        backend.createDirectory(vault.dirPath(""))
        return vault
    }

    suspend fun unlock(backend: Backend, crypto: VaultCrypto, passphrase: String): Vault {
        val masterkeyFile = backend.read(Vault.MASTERKEY_FILE_NAME).decodeToString()
        val vaultConfigFile = backend.read(Vault.VAULT_CONFIG_FILE_NAME).decodeToString()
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
            else -> throw BackendException(
                "no vault found at this location; enable 'create new vault' when adding the pair",
            )
        }
    }
}
