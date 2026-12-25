package wattsync.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.FingerprintState
import wattsync.app.R
import wattsync.app.StoredEndpoint
import wattsync.app.defaultEndpoint
import wattsync.app.folderDisplayName
import wattsync.app.toEndpoint
import wattsync.core.model.BackendPreset
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode

/**
 * One side of a pair: the type grid of §4.6, then the fields that type needs, then the test.
 *
 * The section heading belongs to the editor — it prints `Source` or `Target` once — so nothing here prints a label a
 * second time. Every field's label sits above it and its message appears once underneath, when the caller says the
 * field has been touched.
 */
@Composable
fun EndpointEditor(
    endpoint: StoredEndpoint,
    onChange: (StoredEndpoint) -> Unit,
    onPickLocal: () -> Unit,
    presets: List<BackendPreset>,
    portText: String,
    onPortTextChange: (String) -> Unit,
    fingerprintState: FingerprintState?,
    onFetchFingerprint: () -> Unit,
    endpointErrorText: String?,
    portErrorText: String?,
    onFieldBlur: () -> Unit,
    onPortBlur: () -> Unit,
) {
    val context = LocalContext.current
    var presetMenuOpen by remember { mutableStateOf(false) }
    var pendingPreset by remember { mutableStateOf<BackendPreset?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OptionGrid(
            options = BackendType.entries.toList(),
            selected = endpoint.type,
            onSelect = { type ->
                onChange(defaultEndpoint(type))
                onPortTextChange(defaultEndpoint(type).port.toString())
            },
            label = { type -> type.label() },
        )

        if (presets.isNotEmpty()) {
            Box {
                OutlinedButton(onClick = { presetMenuOpen = true }) {
                    Text(stringResource(R.string.editor_apply_preset))
                }
                DropdownMenu(expanded = presetMenuOpen, onDismissRequest = { presetMenuOpen = false }) {
                    presets.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text(preset.name) },
                            onClick = {
                                presetMenuOpen = false
                                pendingPreset = preset
                            },
                        )
                    }
                }
            }
        }

        when (endpoint.type) {
            BackendType.LOCAL -> {
                OutlinedButton(onClick = onPickLocal) {
                    Text(stringResource(R.string.endpoint_pick_folder))
                }
                if (endpoint.location.isNotBlank()) {
                    Text(
                        text = stringResource(
                            R.string.endpoint_folder_chosen,
                            folderDisplayName(context, endpoint.location),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.wattsync.muted,
                    )
                }
                endpointErrorText?.let { FieldError(it) }
            }
            BackendType.WEBDAV -> {
                FormTextField(
                    label = stringResource(R.string.endpoint_webdav_url),
                    value = endpoint.location,
                    onValueChange = { onChange(endpoint.copy(location = it)) },
                    error = endpointErrorText,
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                    onFocusLost = onFieldBlur,
                )
                FormTextField(
                    label = stringResource(R.string.endpoint_webdav_username),
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                )
            }
            BackendType.FILEN_IO -> {
                FormTextField(
                    label = stringResource(R.string.endpoint_filen_email),
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    error = endpointErrorText,
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Email,
                    onFocusLost = onFieldBlur,
                )
                RootPathField(endpoint, onChange)
            }
            BackendType.MEGA_IO -> {
                FormTextField(
                    label = stringResource(R.string.endpoint_mega_email),
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    error = endpointErrorText,
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Email,
                    onFocusLost = onFieldBlur,
                )
                RootPathField(
                    endpoint,
                    onChange,
                    supporting = stringResource(R.string.endpoint_mega_shares),
                )
            }
            BackendType.PROTON_DRIVE -> {
                Text(
                    stringResource(R.string.endpoint_proton_experimental),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.wattsync.muted,
                )
                FormTextField(
                    label = stringResource(R.string.endpoint_proton_email),
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    error = endpointErrorText,
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Email,
                    onFocusLost = onFieldBlur,
                )
                RootPathField(endpoint, onChange)
            }
            BackendType.SMB -> {
                FormTextField(
                    label = stringResource(R.string.endpoint_smb_host),
                    value = endpoint.location,
                    onValueChange = { onChange(endpoint.copy(location = it)) },
                    error = endpointErrorText,
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                    onFocusLost = onFieldBlur,
                )
                FormTextField(
                    label = stringResource(R.string.endpoint_port),
                    value = portText,
                    onValueChange = { text ->
                        onPortTextChange(text.filter { it.isDigit() })
                        text.toIntOrNull()?.takeIf { it in 1..65535 }?.let { port ->
                            onChange(endpoint.copy(port = port))
                        }
                    },
                    error = portErrorText,
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                    onFocusLost = onPortBlur,
                )
                RootPathField(
                    endpoint,
                    onChange,
                    label = stringResource(R.string.endpoint_smb_share),
                    supporting = stringResource(R.string.endpoint_smb_share_help),
                )
                FormTextField(
                    label = stringResource(R.string.endpoint_smb_domain),
                    value = endpoint.domain.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(domain = it.ifBlank { null })) },
                )
                FormTextField(
                    label = stringResource(R.string.endpoint_smb_username),
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                )
            }
            BackendType.SFTP -> {
                FormTextField(
                    label = stringResource(R.string.endpoint_sftp_host),
                    value = endpoint.location,
                    onValueChange = { onChange(endpoint.copy(location = it)) },
                    error = endpointErrorText,
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                    onFocusLost = onFieldBlur,
                )
                FormTextField(
                    label = stringResource(R.string.endpoint_port),
                    value = portText,
                    onValueChange = { text ->
                        onPortTextChange(text.filter { it.isDigit() })
                        text.toIntOrNull()?.takeIf { it in 1..65535 }?.let { port ->
                            onChange(endpoint.copy(port = port))
                        }
                    },
                    error = portErrorText,
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                    onFocusLost = onPortBlur,
                )
                FormTextField(
                    label = stringResource(R.string.endpoint_sftp_username),
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                )
                RootPathField(endpoint, onChange, label = stringResource(R.string.endpoint_sftp_root))
                FieldLabel(stringResource(R.string.endpoint_auth))
                OptionGrid(
                    options = SftpAuthMode.entries.toList(),
                    selected = endpoint.authMode,
                    onSelect = { mode -> onChange(endpoint.copy(authMode = mode)) },
                    label = { mode ->
                        stringResource(
                            if (mode == SftpAuthMode.PASSWORD) {
                                R.string.endpoint_auth_password
                            } else {
                                R.string.endpoint_auth_key
                            },
                        )
                    },
                    columns = 2,
                )
                FormTextField(
                    label = stringResource(R.string.endpoint_sftp_fingerprint),
                    value = endpoint.hostKeyFingerprint.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(hostKeyFingerprint = it.ifBlank { null })) },
                    supporting = stringResource(R.string.endpoint_sftp_fingerprint_help),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onFetchFingerprint,
                        enabled = fingerprintState?.running != true && endpoint.location.isNotBlank(),
                    ) {
                        Text(
                            stringResource(
                                if (fingerprintState?.running == true) {
                                    R.string.editor_test_running
                                } else {
                                    R.string.action_fetch
                                },
                            ),
                        )
                    }
                }
                fingerprintState?.message?.let { message ->
                    Text(
                        text = message.asString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.wattsync.muted,
                    )
                }
            }
        }
    }

    pendingPreset?.let { preset ->
        AlertDialog(
            onDismissRequest = { pendingPreset = null },
            title = { Text(stringResource(R.string.editor_preset_confirm_title)) },
            text = { Text(stringResource(R.string.editor_preset_confirm_body, preset.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onChange(preset.toEndpoint())
                        onPortTextChange(preset.port.toString())
                        pendingPreset = null
                    },
                ) { Text(stringResource(R.string.editor_preset_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingPreset = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun RootPathField(
    endpoint: StoredEndpoint,
    onChange: (StoredEndpoint) -> Unit,
    supporting: String? = null,
    label: String = stringResource(R.string.endpoint_root_optional),
) {
    FormTextField(
        label = label,
        value = endpoint.rootPath,
        onValueChange = { onChange(endpoint.copy(rootPath = it)) },
        supporting = supporting,
    )
}
