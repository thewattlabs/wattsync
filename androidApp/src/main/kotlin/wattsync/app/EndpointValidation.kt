package wattsync.app

import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode

fun BackendType.label(): String = when (this) {
    BackendType.LOCAL -> "Local"
    BackendType.WEBDAV -> "WebDAV"
    BackendType.FILEN_IO -> "filen.io"
    BackendType.SFTP -> "SFTP"
    BackendType.MEGA_IO -> "MEGA"
    BackendType.PROTON_DRIVE -> "Proton Drive"
}

fun defaultEndpoint(type: BackendType) = StoredEndpoint(
    type = type,
    location = when (type) {
        BackendType.WEBDAV -> "https://"
        BackendType.FILEN_IO -> "filen.io"
        else -> ""
    },
    rootPath = if (type == BackendType.FILEN_IO || type == BackendType.SFTP) "/" else "",
)

fun StoredEndpoint.requiresCredentialInput(): Boolean = when (type) {
    BackendType.LOCAL -> false
    BackendType.WEBDAV -> username != null
    BackendType.FILEN_IO, BackendType.SFTP, BackendType.MEGA_IO, BackendType.PROTON_DRIVE -> true
}

fun StoredEndpoint.requiresSavedCredentials(): Boolean = requiresCredentialInput()

fun endpointError(endpoint: StoredEndpoint): String? {
    if (endpoint.rootPath.split('/', '\\').any { it == ".." }) {
        return "Root path must not contain '..'."
    }
    return when (endpoint.type) {
        BackendType.LOCAL -> if (endpoint.location.isBlank()) "Pick a local folder." else null
        BackendType.WEBDAV -> when {
            endpoint.location.startsWith("https://") -> null
            endpoint.location.startsWith("http://") ->
                "WebDAV credentials and files must not travel over plain HTTP; use an https:// URL."
            else -> "Enter a valid WebDAV HTTPS URL."
        }
        BackendType.FILEN_IO -> if (endpoint.username.isNullOrBlank()) {
            "Enter the filen.io account email."
        } else {
            null
        }
        BackendType.MEGA_IO -> if (endpoint.username.isNullOrBlank()) {
            "Enter the MEGA account email."
        } else {
            null
        }
        BackendType.PROTON_DRIVE -> if (endpoint.username.isNullOrBlank()) {
            "Enter the Proton account email."
        } else {
            null
        }
        BackendType.SFTP -> {
            val fingerprint = endpoint.hostKeyFingerprint
                ?.replace(":", "")
                ?.replace(" ", "")
            when {
                endpoint.location.isBlank() -> "Enter the SFTP host."
                endpoint.username.isNullOrBlank() -> "Enter the SFTP username."
                fingerprint == null || fingerprint.length != 64 ||
                    fingerprint.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' } ->
                    "Enter the 64-character SHA-256 host key fingerprint."
                else -> null
            }
        }
    }
}

fun credentialsError(
    endpoint: StoredEndpoint,
    password: String,
    privateKey: String,
    required: Boolean,
    side: String,
): String? {
    if (!required) return null
    return when (endpoint.type) {
        BackendType.LOCAL, BackendType.WEBDAV -> null
        BackendType.FILEN_IO -> if (password.isBlank()) {
            "$side filen.io password is required."
        } else {
            null
        }
        BackendType.MEGA_IO -> if (password.isBlank()) {
            "$side MEGA password is required."
        } else {
            null
        }
        BackendType.PROTON_DRIVE -> if (password.isBlank()) {
            "$side Proton password is required."
        } else {
            null
        }
        BackendType.SFTP -> when (endpoint.authMode) {
            SftpAuthMode.PASSWORD -> if (password.isBlank()) {
                "$side SFTP password is required."
            } else {
                null
            }
            SftpAuthMode.PRIVATE_KEY -> if (privateKey.isBlank()) {
                "$side SFTP private key is required."
            } else {
                null
            }
        }
    }
}
