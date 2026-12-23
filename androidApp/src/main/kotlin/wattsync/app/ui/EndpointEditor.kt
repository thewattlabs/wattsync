package wattsync.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import wattsync.core.model.SftpAuthMode
import wattsync.app.StoredEndpoint
import wattsync.app.defaultEndpoint
import wattsync.app.toEndpoint
import wattsync.app.label
import wattsync.core.model.BackendPreset
import wattsync.core.model.BackendType

@Composable
fun EndpointEditor(
    label: String,
    endpoint: StoredEndpoint,
    onChange: (StoredEndpoint) -> Unit,
    onPickLocal: () -> Unit,
    presets: List<BackendPreset> = emptyList(),
) {
    Column {
        Text(label, style = MaterialTheme.typography.titleMedium)
        if (presets.isNotEmpty()) {
            Text("Use a saved preset:", style = MaterialTheme.typography.bodySmall)
            presets.chunked(2).forEach { row ->
                Row {
                    row.forEach { preset ->
                        FilterChip(
                            selected = false,
                            onClick = { onChange(preset.toEndpoint()) },
                            label = { Text(preset.name) },
                        )
                    }
                }
            }
        }
        BackendType.entries.chunked(2).forEach { types ->
            Row {
                types.forEach { type ->
                    FilterChip(
                        selected = endpoint.type == type,
                        onClick = { onChange(defaultEndpoint(type)) },
                        label = { Text(type.label()) },
                    )
                }
            }
        }
        when (endpoint.type) {
            BackendType.LOCAL -> Button(onClick = onPickLocal) {
                Text(if (endpoint.location.isBlank()) "Pick local folder" else "Local folder selected")
            }
            BackendType.WEBDAV -> {
                OutlinedTextField(
                    value = endpoint.location,
                    onValueChange = { onChange(endpoint.copy(location = it)) },
                    label = { Text("WebDAV URL") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text("WebDAV username (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            BackendType.FILEN_IO -> {
                Text(
                    "Native filen.io API with end-to-end encryption (auth v2/v3).",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text("filen.io email") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.rootPath,
                    onValueChange = { onChange(endpoint.copy(rootPath = it)) },
                    label = { Text("Root path (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            BackendType.MEGA_IO -> {
                Text(
                    "MEGA account, through the official MEGA SDK (end-to-end encrypted).",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text("MEGA email") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.rootPath,
                    onValueChange = { onChange(endpoint.copy(rootPath = it)) },
                    label = { Text("Folder inside the drive (optional)") },
                    supportingText = {
                        Text(
                            "A folder another account shares with you is " +
                                "in-shares/<owner>/<folder>, and is read-only.",
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            BackendType.PROTON_DRIVE -> {
                Text(
                    "Proton Drive, end-to-end encrypted, through this app's own client. Experimental: " +
                        "never run against a real account yet.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text("Proton account email") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.rootPath,
                    onValueChange = { onChange(endpoint.copy(rootPath = it)) },
                    label = { Text("Folder inside the drive (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            BackendType.SFTP -> {
                OutlinedTextField(
                    value = endpoint.location,
                    onValueChange = { onChange(endpoint.copy(location = it)) },
                    label = { Text("SFTP host") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.port.toString(),
                    onValueChange = {
                        onChange(endpoint.copy(port = it.toIntOrNull()?.coerceIn(1, 65535) ?: 22))
                    },
                    label = { Text("SFTP port") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text("SFTP username") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.rootPath,
                    onValueChange = { onChange(endpoint.copy(rootPath = it)) },
                    label = { Text("Remote root path") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.hostKeyFingerprint.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(hostKeyFingerprint = it.ifBlank { null })) },
                    label = { Text("SHA-256 host key fingerprint (hex)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row {
                    SftpAuthMode.entries.forEach { authMode ->
                        FilterChip(
                            selected = endpoint.authMode == authMode,
                            onClick = { onChange(endpoint.copy(authMode = authMode)) },
                            label = {
                                Text(if (authMode == SftpAuthMode.PASSWORD) "Password" else "Private key")
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun VaultSection(
    label: String,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    passphrase: TextFieldState,
    passphraseLabel: String,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = enabled, onCheckedChange = onEnabledChange)
        Text(label)
    }
    if (enabled) {
        SecretField(passphrase, passphraseLabel)
    }
}

@Composable
fun CredentialFields(endpoint: StoredEndpoint, state: CredentialState, side: String) {
    when (endpoint.type) {
        BackendType.LOCAL -> Unit
        BackendType.WEBDAV -> if (endpoint.username != null) {
            SecretField(state.password, "$side WebDAV password")
        }
        BackendType.MEGA_IO -> {
            SecretField(state.password, "$side MEGA password")
            SecretField(state.twoFactorCode, "$side 2FA code (manual runs only, not saved)")
        }
        BackendType.FILEN_IO -> {
            SecretField(state.password, "$side filen.io password")
            SecretField(state.twoFactorCode, "$side 2FA code (manual runs only, not saved)")
        }
        BackendType.PROTON_DRIVE -> {
            SecretField(state.password, "$side Proton password")
            SecretField(state.twoFactorCode, "$side 2FA code (manual runs only, not saved)")
        }
        BackendType.SFTP -> when (endpoint.authMode) {
            SftpAuthMode.PASSWORD -> SecretField(state.password, "$side SFTP password")
            SftpAuthMode.PRIVATE_KEY -> {
                SecretField(state.privateKey, "$side SFTP private key (PEM)")
                SecretField(state.privateKeyPassphrase, "$side private key passphrase (optional)")
            }
        }
    }
}

@Composable
private fun SecretField(state: TextFieldState, label: String) {
    OutlinedSecureTextField(
        state = state,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
    )
}
