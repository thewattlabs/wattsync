package wattsync.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.FingerprintState
import wattsync.app.R
import wattsync.app.StoredEndpoint
import wattsync.app.defaultEndpoint
import wattsync.app.folderDisplayName
import wattsync.app.portError
import wattsync.app.toEndpoint
import wattsync.core.model.BackendPreset
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode

@Composable
fun EndpointEditor(
    label: String,
    endpoint: StoredEndpoint,
    onChange: (StoredEndpoint) -> Unit,
    onPickLocal: () -> Unit,
    presets: List<BackendPreset>,
    portText: String,
    onPortTextChange: (String) -> Unit,
    fingerprintState: FingerprintState?,
    onFetchFingerprint: () -> Unit,
) {
    val context = LocalContext.current
    var pendingPreset by remember { mutableStateOf<BackendPreset?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        if (presets.isNotEmpty()) {
            Text(stringResource(R.string.editor_apply_preset), style = MaterialTheme.typography.bodySmall)
            Column {
                presets.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { preset ->
                            FilterChip(
                                selected = endpoint == preset.toEndpoint(),
                                onClick = { pendingPreset = preset },
                                label = { Text(preset.name) },
                            )
                        }
                    }
                }
            }
        }
        Column {
            BackendType.entries.chunked(3).forEach { types ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    types.forEach { type ->
                        FilterChip(
                            selected = endpoint.type == type,
                            onClick = {
                                onChange(defaultEndpoint(type))
                                onPortTextChange(defaultEndpoint(type).port.toString())
                            },
                            label = { Text(type.label()) },
                        )
                    }
                }
            }
        }
        when (endpoint.type) {
            BackendType.LOCAL -> {
                Button(onClick = onPickLocal) {
                    Text(stringResource(R.string.endpoint_pick_folder))
                }
                if (endpoint.location.isNotBlank()) {
                    Text(
                        text = stringResource(
                            R.string.endpoint_folder_chosen,
                            folderDisplayName(context, endpoint.location),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            BackendType.WEBDAV -> {
                OutlinedTextField(
                    value = endpoint.location,
                    onValueChange = { onChange(endpoint.copy(location = it)) },
                    label = { Text(stringResource(R.string.endpoint_webdav_url)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text(stringResource(R.string.endpoint_webdav_username)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }
            BackendType.FILEN_IO -> {
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text(stringResource(R.string.endpoint_filen_email)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                RootPathField(endpoint, onChange)
            }
            BackendType.MEGA_IO -> {
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text(stringResource(R.string.endpoint_mega_email)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                RootPathField(endpoint, onChange, supporting = stringResource(R.string.endpoint_mega_shares))
            }
            BackendType.PROTON_DRIVE -> {
                Text(
                    stringResource(R.string.endpoint_proton_experimental),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text(stringResource(R.string.endpoint_proton_email)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                RootPathField(endpoint, onChange)
            }
            BackendType.SFTP -> {
                OutlinedTextField(
                    value = endpoint.location,
                    onValueChange = { onChange(endpoint.copy(location = it)) },
                    label = { Text(stringResource(R.string.endpoint_sftp_host)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { text ->
                        onPortTextChange(text.filter { it.isDigit() })
                        text.toIntOrNull()?.takeIf { it in 1..65535 }?.let { port ->
                            onChange(endpoint.copy(port = port))
                        }
                    },
                    label = { Text(stringResource(R.string.endpoint_sftp_port)) },
                    isError = portError(portText) != null,
                    supportingText = portError(portText)?.let { error ->
                        { Text(stringResource(error)) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text(stringResource(R.string.endpoint_sftp_username)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                RootPathField(endpoint, onChange, label = stringResource(R.string.endpoint_sftp_root))
                OutlinedTextField(
                    value = endpoint.hostKeyFingerprint.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(hostKeyFingerprint = it.ifBlank { null })) },
                    label = { Text(stringResource(R.string.endpoint_sftp_fingerprint)) },
                    supportingText = {
                        Column {
                            Text(
                                stringResource(R.string.endpoint_sftp_fingerprint_help),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            fingerprintState?.message?.let {
                                Text(it.asString(), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(
                        onClick = onFetchFingerprint,
                        enabled = !fingerprintState?.running.orFalse() && endpoint.location.isNotBlank(),
                        label = {
                            Text(
                                when {
                                    fingerprintState?.running == true -> stringResource(R.string.editor_test_running)
                                    else -> stringResource(R.string.action_fetch)
                                },
                            )
                        },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SftpAuthMode.entries.forEach { mode ->
                        FilterChip(
                            selected = endpoint.authMode == mode,
                            onClick = { onChange(endpoint.copy(authMode = mode)) },
                            label = {
                                Text(
                                    stringResource(
                                        if (mode == SftpAuthMode.PASSWORD) {
                                            R.string.endpoint_auth_password
                                        } else {
                                            R.string.endpoint_auth_key
                                        },
                                    ),
                                )
                            },
                        )
                    }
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

private fun Boolean?.orFalse(): Boolean = this == true

@Composable
private fun RootPathField(
    endpoint: StoredEndpoint,
    onChange: (StoredEndpoint) -> Unit,
    supporting: String? = null,
    label: String = stringResource(R.string.endpoint_root_optional),
) {
    OutlinedTextField(
        value = endpoint.rootPath,
        onValueChange = { onChange(endpoint.copy(rootPath = it)) },
        label = { Text(label) },
        supportingText = supporting?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
    )
}
