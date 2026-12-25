package wattsync.app

import wattsync.app.ui.UiText
import wattsync.app.ui.text
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode

fun defaultEndpoint(type: BackendType) = StoredEndpoint(
    type = type,
    location = when (type) {
        BackendType.WEBDAV -> "https://"
        BackendType.FILEN_IO -> "filen.io"
        else -> ""
    },
    rootPath = when (type) {
        BackendType.FILEN_IO, BackendType.SFTP -> "/"
        // An SMB location starts with the share, so there is nothing honest to prefill: "/" would name no share and
        // the editor has to say so before the pair can be saved.
        else -> ""
    },
    port = when (type) {
        BackendType.SMB -> 445
        else -> 22
    },
)

fun StoredEndpoint.requiresCredentialInput(): Boolean = when (type) {
    BackendType.LOCAL -> false
    BackendType.WEBDAV -> username != null
    BackendType.FILEN_IO, BackendType.SFTP, BackendType.SMB, BackendType.MEGA_IO, BackendType.PROTON_DRIVE -> true
}

fun StoredEndpoint.requiresSavedCredentials(): Boolean = requiresCredentialInput()

/** Whether this backend is reached on a port the user may change, so the editor shows the field and checks it. */
fun BackendType.hasPort(): Boolean = this == BackendType.SFTP || this == BackendType.SMB

/**
 * Whether signing in needs a code only a person can supply.
 *
 * These three ask for a one-time code after the password, so a scheduled run has nobody to answer. The editor refuses
 * to save a schedule for them instead of letting the pair fail at every interval.
 */
fun StoredEndpoint.requiresInteractiveCode(): Boolean = when (type) {
    BackendType.FILEN_IO, BackendType.MEGA_IO, BackendType.PROTON_DRIVE -> true
    // SMB signs in with a password and a domain, asks for no second factor, so a scheduled run may use it.
    BackendType.LOCAL, BackendType.WEBDAV, BackendType.SFTP, BackendType.SMB -> false
}

fun endpointError(endpoint: StoredEndpoint): Int? {
    if (endpoint.rootPath.split('/', '\\').any { it == ".." }) {
        return R.string.endpoint_root_error
    }
    if (endpoint.type.hasPort() && endpoint.port !in 1..65535) {
        return R.string.endpoint_port_error
    }
    return when (endpoint.type) {
        BackendType.LOCAL -> if (endpoint.location.isBlank()) R.string.endpoint_pick_folder else null
        BackendType.WEBDAV ->
            if (endpoint.location.startsWith("https://") && endpoint.location.length > "https://".length) {
                null
            } else {
                R.string.endpoint_webdav_url_error
            }
        BackendType.FILEN_IO -> if (endpoint.username.isNullOrBlank()) {
            R.string.endpoint_filen_email_error
        } else {
            null
        }
        BackendType.MEGA_IO -> if (endpoint.username.isNullOrBlank()) {
            R.string.endpoint_mega_email_error
        } else {
            null
        }
        BackendType.PROTON_DRIVE -> if (endpoint.username.isNullOrBlank()) {
            R.string.endpoint_proton_email_error
        } else {
            null
        }
        BackendType.SMB -> when {
            endpoint.location.isBlank() -> R.string.endpoint_smb_host_error
            endpoint.rootPath.isBlank() -> R.string.endpoint_smb_share_error
            endpoint.username.isNullOrBlank() -> R.string.endpoint_smb_username_error
            else -> null
        }
        BackendType.SFTP -> {
            val fingerprint = endpoint.hostKeyFingerprint
                ?.replace(":", "")
                ?.replace(" ", "")
            when {
                endpoint.location.isBlank() -> R.string.endpoint_sftp_host_error
                endpoint.username.isNullOrBlank() -> R.string.endpoint_sftp_username_error
                fingerprint == null || fingerprint.length != 64 ||
                    fingerprint.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' } ->
                    R.string.endpoint_sftp_fingerprint_error
                else -> null
            }
        }
    }
}

fun portError(port: String): Int? {
    val value = port.trim().toIntOrNull() ?: return R.string.endpoint_port_error
    return if (value in 1..65535) null else R.string.endpoint_port_error
}

fun credentialsError(
    endpoint: StoredEndpoint,
    password: String,
    privateKey: String,
    required: Boolean,
    sideName: String,
): UiText? {
    if (!required) return null
    return when (endpoint.type) {
        BackendType.LOCAL, BackendType.WEBDAV -> null
        BackendType.FILEN_IO, BackendType.MEGA_IO, BackendType.PROTON_DRIVE ->
            if (password.isBlank()) text(R.string.cred_password_required, sideName) else null
        BackendType.SMB ->
            if (password.isBlank()) text(R.string.cred_password_required, sideName) else null
        BackendType.SFTP -> when (endpoint.authMode) {
            SftpAuthMode.PASSWORD ->
                if (password.isBlank()) text(R.string.cred_password_required, sideName) else null
            SftpAuthMode.PRIVATE_KEY ->
                if (privateKey.isBlank()) text(R.string.cred_private_key_required, sideName) else null
        }
    }
}
