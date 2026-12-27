package wattsync.app

import android.net.Uri
import java.io.File
import androidx.documentfile.provider.DocumentFile
import wattsync.core.filen.FilenBackend
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.filen.JniFilenCrypto
import wattsync.core.local.SafLocalBackend
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode
import wattsync.core.sftp.SftpBackend
import wattsync.core.sftp.SftpConfig
import wattsync.core.smb.SmbBackend
import wattsync.core.smb.SmbConfig
import wattsync.core.smb.SmbjGateway
import wattsync.core.mega.MegaBackend
import wattsync.core.proton.JniProtonContentCipher
import wattsync.core.proton.JniProtonKeyring
import wattsync.core.proton.ProtonAccountKeys
import wattsync.core.proton.ProtonAuthClient
import wattsync.core.proton.ProtonCoreClient
import wattsync.core.proton.ProtonLogin
import wattsync.core.proton.SecretStoreProtonSessionStore
import wattsync.core.proton.JniProtonSrp
import wattsync.core.proton.SrpProtonSessionSource
import wattsync.core.proton.drive.ProtonDriveTransport
import wattsync.core.proton.drive.openDrive
import wattsync.app.proton.ProtonBuildIdentity
import wattsync.core.spi.Backend
import wattsync.core.spi.NotFoundException
import wattsync.core.vault.JniVaultCrypto
import wattsync.core.vault.StaleVaultPassphraseException
import wattsync.core.vault.VaultBackend
import wattsync.core.vault.VaultManager
import wattsync.core.vault.VaultUnlockException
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
    SMB,
    MEGA,
    PROTON,
}

internal fun backendKindFor(type: BackendType): BackendKind = when (type) {
    BackendType.LOCAL -> BackendKind.SAF
    BackendType.WEBDAV -> BackendKind.WEBDAV
    BackendType.FILEN_IO -> BackendKind.FILEN
    BackendType.SFTP -> BackendKind.SFTP
    BackendType.SMB -> BackendKind.SMB
    BackendType.MEGA_IO -> BackendKind.MEGA
    BackendType.PROTON_DRIVE -> BackendKind.PROTON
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
        vaultPassphrase: String? = null,
    ): OpenedBackend {
        val closeables = mutableListOf<suspend () -> Unit>()
        try {
            val inner = create(pair, endpoint, side, credentials, closeables)
            val vaulted = if (side == PairRunner.SOURCE_SIDE) pair.sourceVault else pair.targetVault
            if (!vaulted) return OpenedBackend(inner, closeables.toList())
            val stored = services.secrets.get(vaultSecretKey(pair.id, side))
            val vault = try {
                VaultManager.resolve(
                    inner,
                    JniVaultCrypto(),
                    vaultPassphrase ?: stored,
                    createIfMissing = allowVaultCreation && pair.vaultMode == VaultMode.CREATE_NEW,
                    repair = allowVaultCreation,
                )
            } catch (e: VaultUnlockException) {
                throw unlockFailure(side, vaultPassphrase, stored, e)
            } catch (e: NotFoundException) {
                if (pair.vaultMode != VaultMode.CREATE_NEW) throw e
                throw NotFoundException(
                    "this pair creates its vault on the first run; until then there is nothing at this " +
                        "location to browse",
                    e,
                )
            }
            val vaultBackend = VaultBackend(inner, vault, allowRepair = allowVaultCreation)
            closeables.add { vaultBackend.close() }
            return OpenedBackend(vaultBackend, closeables.toList())
        } catch (e: Exception) {
            closeables.forEach { close -> runCatching { close() } }
            throw e
        }
    }

    /**
     * A passphrase that does not open the vault is one of two things, and they need different
     * answers. If the user just typed it, they mistyped it. If it came out of the Keystore, it was
     * right when it was saved and the vault has moved on — Cryptomator rewrites the masterkey when
     * the passphrase changes anywhere else — so saying "wrong passphrase" would send them looking
     * for a typo that does not exist.
     */
    private fun unlockFailure(
        side: String,
        offered: String?,
        stored: String?,
        failure: VaultUnlockException,
    ): Exception {
        if (offered != null || stored == null) return failure
        return StaleVaultPassphraseException(
            "the passphrase saved for the ${side} vault of this pair no longer unlocks it; " +
                "it was probably changed somewhere else, so enter it again",
            failure,
        )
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
                MessageDigestHasher(),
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
        BackendKind.SMB -> {
            val username = endpoint.username?.takeIf { it.isNotBlank() }
                ?: throw MissingCredentialException("SMB username is missing for the $side side")
            val password = passwordFor(credentials, side)
                ?: services.secrets.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
                ?: throw MissingCredentialException(
                    "SMB password is missing for the $side side; enter it and save it in Keystore",
                )
            val config = SmbConfig(
                host = endpoint.location,
                rootPath = endpoint.rootPath,
                username = username,
                password = password,
                domain = endpoint.domain,
                port = endpoint.port,
            )
            SmbBackend(config, SmbjGateway(config)).also { backend -> closeables.add { backend.close() } }
        }
        BackendKind.PROTON -> {
            val email = endpoint.username?.takeIf { it.isNotBlank() }
                ?: throw MissingCredentialException("Proton email is missing for the $side side")
            val password = passwordFor(credentials, side)
                ?: services.secrets.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
                ?: throw MissingCredentialException(
                    "Proton password is missing for the $side side; enter it and save it in Keystore",
                )
            val identity = ProtonBuildIdentity.identity()
            val auth = ProtonAuthClient(services.http, JniProtonSrp(), identity)
            val sessions = SrpProtonSessionSource(
                auth,
                SecretStoreProtonSessionStore(services.secrets, protonSessionKey(email)),
                ProtonLogin(email, password, twoFactorFor(credentials, side)),
            )
            val ring = JniProtonKeyring()
            try {
                val core = ProtonCoreClient(services.http, identity)
                val session = sessions.current()
                val keys = core.userKeys(session)
                val salts = core.keySalts(session)
                val addresses = core.addresses(session)
                val account = ProtonAccountKeys(ring).unlock(keys, salts, addresses, password.encodeToByteArray())
                val address = account.defaultAddress()
                val signer = address.keys.firstOrNull()?.handle
                    ?: throw MissingCredentialException(
                        "the Proton address ${address.email} has no unlocked key for the $side side",
                    )
                val transport = ProtonDriveTransport(services.http, identity, sessions)
                val connection = transport.openDrive(
                    keyring = ring,
                    cipher = JniProtonContentCipher(),
                    signer = signer,
                    signatureAddress = address.email,
                    rootPath = endpoint.rootPath,
                )
                closeables.add { connection.close() }
                closeables.add { account.close() }
                closeables.add { ring.close() }
                connection.backend
            } catch (e: Exception) {
                ring.close()
                throw e
            }
        }
        BackendKind.MEGA -> {
            val email = endpoint.username?.takeIf { it.isNotBlank() }
                ?: throw MissingCredentialException("MEGA email is missing for the $side side")
            val sessionKey = credentialSecretKey(pair.id, side, CredentialKind.SESSION)
            val session = services.secrets.get(sessionKey)
            val password = passwordFor(credentials, side)
                ?: services.secrets.get(credentialSecretKey(pair.id, side, CredentialKind.PASSWORD))
            if (session == null && password == null) {
                throw MissingCredentialException(
                    "MEGA password is missing for the $side side; enter it and save it in Keystore",
                )
            }
            val gateway = SwigMegaGateway(
                cacheDirectory = File(services.context.cacheDir, MEGA_CACHE_DIR),
                email = email,
                password = password,
                session = session,
                pin = twoFactorFor(credentials, side),
                onSession = { key -> services.secrets.put(sessionKey, key) },
            )
            MegaBackend(gateway, endpoint.rootPath, accountId = email)
                .also { closeables.add { gateway.close() } }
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

    /**
     * Where one Proton account's session is kept.
     *
     * Keyed by the email rather than by the pair, because a session belongs to the account: two pairs on one domain
     * share a login, and two accounts in the app must not overwrite each other's tokens. Proton rotates a refresh token
     * when it is used, so a session is not something to share between *different* clients of one account either — each
     * pair keeps its own copy, which is why this is a key and not a shared object.
     */
    private fun protonSessionKey(email: String): String =
        "${SecretStoreProtonSessionStore.DEFAULT_KEY}.${email.lowercase()}"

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
