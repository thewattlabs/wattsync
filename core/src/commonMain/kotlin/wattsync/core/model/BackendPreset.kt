package wattsync.core.model

import kotlinx.serialization.Serializable

/**
 * A named endpoint configuration the user can reuse across sync pairs.
 *
 * It carries no credentials: a preset is everything except the password or private key, which are
 * asked for again and stored per pair in the Android Keystore. [location] is a URL, a host name or
 * a persisted folder URI, so a preset is configuration the user owns, not a secret.
 */
@Serializable
data class BackendPreset(
    val id: String,
    val name: String,
    val type: BackendType,
    val location: String = "",
    val rootPath: String = "",
    val username: String? = null,
    /** The SMB workgroup or domain, when the account is a domain account. Not a secret, so a preset keeps it. */
    val domain: String? = null,
    val port: Int = 22,
    val hostKeyFingerprint: String? = null,
    val authMode: SftpAuthMode = SftpAuthMode.PASSWORD,
    val createdAtEpochMillis: Long,
)
