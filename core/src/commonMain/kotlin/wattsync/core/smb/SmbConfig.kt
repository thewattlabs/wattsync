package wattsync.core.smb

import wattsync.core.paths.Paths
import wattsync.core.spi.ValidationException

/**
 * Everything one SMB side needs, in the vocabulary SFTP already established: a host, a port, a credential, a confined
 * root and three timeouts.
 *
 * **The share is the first segment of [rootPath].** `"/photos/2024"` means the share `photos`, confined to its folder
 * `2024`; `"/photos"` means the whole share. That keeps one description of a confined root across the two socket
 * protocols instead of inventing a `share` field the rest of the app has no concept of, and it makes [folder] the exact
 * analogue of SFTP's `remoteRoot`.
 *
 * **A plain class, not a data class**, so the password cannot reach a log line through `toString`; the credential lives
 * in the Android Keystore and is handed in per run.
 *
 * **Refusals happen here, before a socket is opened.** A blank host, a port outside 1..65535, an empty share, a name an
 * SMB server cannot store: all of them are [ValidationException]s at construction, so a mistyped pair fails with a
 * sentence rather than with a logon attempt.
 */
class SmbConfig(
    val host: String,
    rootPath: String,
    val username: String,
    val password: String?,
    val domain: String? = null,
    val port: Int = 445,
    /**
     * Whether the logon must be signed.
     *
     * On by default. NTLM without signing is relayable: a host on the path can pass the exchange to a server the user
     * never chose, so the weaker setting is a decision the pair has to make on purpose — the same shape as WebDAV's
     * refusal of credentials over `http://`, and for the same reason.
     */
    val requireSigning: Boolean = true,
    /** Whether the share must be encrypted in flight (SMB 3 only; the server decides whether it can). */
    val requireEncryption: Boolean = false,
    val connectTimeoutMillis: Int = 30_000,
    /**
     * How long one request may wait for its answer, which is smbj's read/write timeout.
     *
     * It is not a deadline by itself: a server that keeps the transport alive while it never answers leaves this
     * untouched. [callTimeoutMillis] is what bounds that case.
     */
    val operationTimeoutMillis: Int = 60_000,
    /**
     * How long one [wattsync.core.spi.Backend] call may take before it is abandoned.
     *
     * Enforced by closing the connection from a watchdog, because nothing else interrupts smbj's blocking read and
     * closing the connection is what wakes it. A listing is many requests, so the largest tree a run scans sets this,
     * not the slowest single file.
     */
    val callTimeoutMillis: Int = 300_000,
) {

    /** The share the pair lives in: the first segment of the configured root. */
    val share: String

    /** The confined folder inside [share]; empty when the pair is rooted at the share. */
    val folder: String

    init {
        require(host.isNotBlank()) { "SMB host must not be blank" }
        require(port in 1..65535) { "SMB port must be between 1 and 65535" }
        require(username.isNotBlank()) { "SMB username must not be blank" }
        require(password != null) { "SMB password is required" }
        require(connectTimeoutMillis > 0) { "SMB connect timeout must be positive" }
        require(operationTimeoutMillis > 0) { "SMB operation timeout must be positive" }
        require(callTimeoutMillis > 0) { "SMB call timeout must be positive" }
        if (requireEncryption && !requireSigning) {
            throw ValidationException(
                "an encrypted SMB share is also a signed one; requiring encryption without signing describes " +
                    "nothing a server can honour",
            )
        }
        val normalized = Paths.normalize(rootPath)
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) {
            throw ValidationException(
                "an SMB location starts with the share to use, for example /photos or /photos/2024; " +
                    "\"$rootPath\" names no share",
            )
        }
        share = segments.first()
        folder = segments.drop(1).joinToString("/")
        try {
            SmbNames.validatePath(folder)
        } catch (e: ValidationException) {
            throw ValidationException("the SMB folder \"$folder\" cannot be addressed: ${e.message}")
        }
    }

    override fun toString(): String =
        "SmbConfig(host=$host, port=$port, share=$share, folder=$folder, username=$username, " +
            "domain=${domain ?: ""}, signing=$requireSigning, encryption=$requireEncryption)"
}
