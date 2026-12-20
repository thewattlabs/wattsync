package wattsync.app

import android.net.Uri
import java.io.File
import androidx.documentfile.provider.DocumentFile
import wattsync.core.filen.FilenBackend
import wattsync.core.filen.JniFilenCrypto
import wattsync.core.local.SafLocalBackend
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode
import wattsync.core.sftp.SftpBackend
import wattsync.core.sftp.SftpConfig
import wattsync.core.mega.MegaBackend
import wattsync.core.spi.Backend
import wattsync.core.vault.JniVaultCrypto
import wattsync.core.vault.VaultBackend
import wattsync.core.vault.VaultManager
import wattsync.core.webdav.WebDavBackend

/**
 * The construction path one [BackendType] takes.
 *
 * It exists so the mapping is a value a unit test can check, rather than a `when` buried in a
 * method that needs an Android `Context` to run. There is deliberately no "unsupported" member:
 * [backendKindFor] is exhaustive over [BackendType], so adding a type without a backend is a
 * compile error instead of a runtime surprise.
 */
internal enum class BackendKind {
    SAF,
    WEBDAV,
    FILEN,
    SFTP,
    MEGA,
}

internal fun backendKindFor(type: BackendType): BackendKind = when (type) {
    BackendType.LOCAL -> BackendKind.SAF
    BackendType.WEBDAV -> BackendKind.WEBDAV
    BackendType.FILEN_IO -> BackendKind.FILEN
    BackendType.SFTP -> BackendKind.SFTP
    BackendType.MEGA_IO -> BackendKind.MEGA
}

/**
 * A backend together with the sockets behind it, so a caller can always close what it opened.
 *
 * Closing is suspending because an SFTP session disconnects off the calling thread; there is no
 * non-suspending `Closeable` shape this can honestly implement.
 */
class OpenedBackend(val backend: Backend, private val onClose: List<suspend () -> Unit>) {
    suspend fun close() {
        onClose.forEach { close -> runCatching { close() } }
    }
}

/**
 * Builds the backend for one side of a pair: the endpoint itself, plus the vault layer when that
 * side is a Cryptomator vault.
 *
 * It exists because two callers need exactly this and used to disagree: a run opens a vault and may
 * create a missing one, while browsing must never create anything — opening a folder is a read, and
 * a browse that initialised a vault would write a masterkey because a user looked at a screen. The
 * flag is the difference, so it is a parameter rather than a copy of the logic.
 */
class BackendFactory(private val services: AppServices) {

    suspend fun open(
        pair: StoredPair,
        endpoint: StoredEndpoint,
        side: String,
        credentials: RunCredentials = RunCredentials(),
        allowVaultCreation: Boolean = false,
    ): OpenedBackend {
        val closeables = mutableListOf<suspend () -> Unit>()
        try {
            val inner = create(pair, endpoint, side, credentials, closeables)
            val vaulted = if (side == PairRunner.SOURCE_SIDE) pair.sourceVault else pair.targetVault
            if (!vaulted) return OpenedBackend(inner, closeables.toList())
            val vault = VaultManager.resolve(
                inner,
                JniVaultCrypto(),
                services.secrets.get(vaultSecretKey(pair.id, side)),
                createIfMissing = allowVaultCreation && pair.vaultMode == VaultMode.CREATE_NEW,
            )
            return OpenedBackend(VaultBackend(inner, vault), closeables.toList())
        } catch (e: Exception) {
            closeables.forEach { close -> runCatching { close() } }
            throw e
        }
    }

    private suspend fun create(
        pair: StoredPair,
        endpoint: StoredEndpoint,
        side: String,
        credentials: RunCredentials,
        closeables: MutableList<suspend () -> Unit>,
    ): Backend = when (backendKindFor(endpoint.type)) {
        BackendKind.SAF -> {
            val root = DocumentFile.fromTreeUri(services.context, Uri.parse(endpoint.location))
                ?: throw IllegalStateException("Invalid $side local folder")
            SafLocalBackend(services.context, root)
        }
        BackendKind.WEBDAV -> {
            val password = passwordFor(credentials, side)
                ?: services.secrets.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
                ?: if (side == PairRunner.TARGET_SIDE) services.secrets.get(secretKey(pair.id)) else null
            WebDavBackend(services.http, endpoint.location, endpoint.username, password)
        }
        BackendKind.FILEN -> {
            val username = endpoint.username?.takeIf { it.isNotBlank() }
                ?: throw MissingCredentialException("Filen email is missing for the $side side")
            val password = passwordFor(credentials, side)
                ?: services.secrets.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
                ?: throw MissingCredentialException(
                    "Filen password is missing for the $side side; enter it and save it in Keystore",
                )
            FilenBackend.connect(
                services.http,
                JniFilenCrypto(),
                username,
                password,
                twoFactorCode = twoFactorFor(credentials, side) ?: "XXXXXX",
                rootPath = endpoint.rootPath,
            )
        }
        BackendKind.SFTP -> {
            val username = endpoint.username?.takeIf { it.isNotBlank() }
                ?: throw MissingCredentialException("SFTP username is missing for the $side side")
            val fingerprint = endpoint.hostKeyFingerprint
                ?: throw MissingCredentialException("SFTP host key fingerprint is missing for the $side side")
            val config = when (endpoint.authMode) {
                SftpAuthMode.PASSWORD -> SftpConfig(
                    host = endpoint.location,
                    port = endpoint.port,
                    username = username,
                    password = passwordFor(credentials, side)
                        ?: services.secrets.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
                        ?: throw MissingCredentialException(
                            "SFTP password is missing for the $side side; enter it and save it in Keystore",
                        ),
                    hostKeyFingerprint = fingerprint,
                    rootPath = endpoint.rootPath.ifBlank { "/" },
                )
                SftpAuthMode.PRIVATE_KEY -> SftpConfig(
                    host = endpoint.location,
                    port = endpoint.port,
                    username = username,
                    privateKeyPem = privateKeyFor(credentials, side)
                        ?: services.secrets.get(credentialSecretKey(pair.id, side, CredentialKind.PRIVATE_KEY))
                        ?: throw MissingCredentialException(
                            "SFTP private key is missing for the $side side; enter it and save it in Keystore",
                        ),
                    privateKeyPassphrase = passphraseFor(credentials, side)
                        ?: services.secrets.get(
                            credentialSecretKey(pair.id, side, CredentialKind.PRIVATE_KEY_PASSPHRASE),
                        ),
                    hostKeyFingerprint = fingerprint,
                    rootPath = endpoint.rootPath.ifBlank { "/" },
                )
            }
            SftpBackend(config).also { backend -> closeables.add { backend.close() } }
        }
        BackendKind.MEGA -> {
            if (BuildConfig.MEGA_APP_KEY.isBlank()) {
                throw MissingCredentialException(
                    "This build has no MEGA application key (MEGA_APP_KEY), so MEGA cannot authenticate. " +
                        "Rebuild with the key MEGA issues for this client.",
                )
            }
            val email = endpoint.username?.takeIf { it.isNotBlank() }
                ?: throw MissingCredentialException("MEGA email is missing for the $side side")
            val password = passwordFor(credentials, side)
                ?: services.secrets.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
                ?: throw MissingCredentialException(
                    "MEGA password is missing for the $side side; enter it and save it in Keystore",
                )
            val gateway = SwigMegaGateway(
                cacheDirectory = File(services.context.cacheDir, MEGA_CACHE_DIR),
                appKey = BuildConfig.MEGA_APP_KEY,
                email = email,
                password = password,
                pin = twoFactorFor(credentials, side),
            )
            MegaBackend(gateway, endpoint.rootPath).also { closeables.add { gateway.close() } }
        }
    }

    private fun passwordFor(credentials: RunCredentials, side: String) =
        if (side == PairRunner.SOURCE_SIDE) credentials.sourcePassword else credentials.targetPassword

    private fun privateKeyFor(credentials: RunCredentials, side: String) =
        if (side == PairRunner.SOURCE_SIDE) credentials.sourcePrivateKey else credentials.targetPrivateKey

    private fun passphraseFor(credentials: RunCredentials, side: String) =
        if (side == PairRunner.SOURCE_SIDE) {
            credentials.sourcePrivateKeyPassphrase
        } else {
            credentials.targetPrivateKeyPassphrase
        }

    private companion object {
        const val MEGA_CACHE_DIR = "mega-staging"
    }

    private fun twoFactorFor(credentials: RunCredentials, side: String) =
        if (side == PairRunner.SOURCE_SIDE) {
            credentials.sourceTwoFactorCode
        } else {
            credentials.targetTwoFactorCode
        }
}
