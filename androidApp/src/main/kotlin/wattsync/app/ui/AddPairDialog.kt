package wattsync.app.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import wattsync.core.model.BackendPreset
import wattsync.app.AddPairRequest
import wattsync.app.StoredEndpoint
import wattsync.app.VaultMode
import wattsync.app.credentialsError
import wattsync.app.defaultEndpoint
import wattsync.app.endpointError
import wattsync.app.requiresCredentialInput
import wattsync.app.requiresSavedCredentials
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule
import wattsync.core.model.SyncMode

@Composable
fun AddPairDialog(
    onDismiss: () -> Unit,
    onAdd: (AddPairRequest) -> Unit,
    presets: List<BackendPreset> = emptyList(),
    onSavePreset: (StoredEndpoint, String) -> Unit = { _, _ -> },
) {
    var name by remember { mutableStateOf("") }
    var source by remember { mutableStateOf(StoredEndpoint()) }
    var target by remember { mutableStateOf(defaultEndpoint(BackendType.WEBDAV)) }
    var deletionPolicy by remember { mutableStateOf(DeletionPolicy.KEEP_ON_TARGET) }
    var mode by remember { mutableStateOf(SyncMode.BACKUP) }
    var conflictPolicy by remember { mutableStateOf(ConflictPolicy.SOURCE_WINS) }
    var scheduleEnabled by remember { mutableStateOf(false) }
    var intervalText by remember { mutableStateOf("60") }
    var unmeteredOnly by remember { mutableStateOf(true) }
    var sourceVault by remember { mutableStateOf(false) }
    var targetVault by remember { mutableStateOf(false) }
    var vaultMode by remember { mutableStateOf(VaultMode.EXISTING) }
    val sourceVaultPassphrase = remember { TextFieldState() }
    val targetVaultPassphrase = remember { TextFieldState() }
    var saveCredentials by remember { mutableStateOf(false) }
    var allowMassDeletion by remember { mutableStateOf(false) }
    var pickingSource by remember { mutableStateOf(true) }
    var saveSourceAsPreset by remember { mutableStateOf(false) }
    var saveTargetAsPreset by remember { mutableStateOf(false) }
    var sourcePresetName by remember { mutableStateOf("") }
    var targetPresetName by remember { mutableStateOf("") }
    val sourceCredentials = remember { CredentialState() }
    val targetCredentials = remember { CredentialState() }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            if (pickingSource) {
                source = source.copy(location = uri.toString())
            } else {
                target = target.copy(location = uri.toString())
            }
        }
    }
    val schedule = if (scheduleEnabled) {
        Schedule(
            intervalMinutes = (intervalText.toLongOrNull() ?: 60L).coerceAtLeast(15L),
            requireUnmeteredNetwork = unmeteredOnly,
        )
    } else {
        null
    }
    val scheduledCredentialsRequired = schedule != null &&
        (source.requiresSavedCredentials() || target.requiresSavedCredentials())
    val sourceEndpointError = endpointError(source)
    val targetEndpointError = endpointError(target)
    val sourceCredentialsError = credentialsError(
        source,
        sourceCredentials.password.text.toString(),
        sourceCredentials.privateKey.text.toString(),
        saveCredentials || scheduledCredentialsRequired,
        "Source",
    )
    val targetCredentialsError = credentialsError(
        target,
        targetCredentials.password.text.toString(),
        targetCredentials.privateKey.text.toString(),
        saveCredentials || scheduledCredentialsRequired,
        "Target",
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add sync pair") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    modifier = Modifier.fillMaxWidth(),
                )
                EndpointEditor(
                    "Source",
                    source,
                    onChange = { source = it },
                    onPickLocal = {
                        pickingSource = true
                        picker.launch(null)
                    },
                    presets = presets,
                )
                sourceEndpointError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                VaultSection(
                    "Source folder is a Cryptomator vault",
                    sourceVault,
                    { sourceVault = it },
                    sourceVaultPassphrase,
                    "Source vault passphrase",
                )
                CredentialFields(source, sourceCredentials, "Source")
                sourceCredentialsError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

                EndpointEditor(
                    "Target",
                    target,
                    onChange = { target = it },
                    onPickLocal = {
                        pickingSource = false
                        picker.launch(null)
                    },
                    presets = presets,
                )
                targetEndpointError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                VaultSection(
                    "Target is a Cryptomator vault",
                    targetVault,
                    { targetVault = it },
                    targetVaultPassphrase,
                    "Target vault passphrase",
                )
                CredentialFields(target, targetCredentials, "Target")
                targetCredentialsError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

                if (source.requiresCredentialInput() || target.requiresCredentialInput()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = saveCredentials, onCheckedChange = { saveCredentials = it })
                        Text("Save credentials in Android Keystore")
                    }
                }
                if (scheduledCredentialsRequired && !saveCredentials) {
                    Text(
                        "Scheduled runs require saved credentials.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (sourceVault || targetVault) {
                    Text(
                        "Vault passphrases are stored in Android Keystore.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text("Vault mode:", style = MaterialTheme.typography.bodySmall)
                    Row {
                        VaultMode.entries.forEach { item ->
                            FilterChip(
                                selected = vaultMode == item,
                                onClick = { vaultMode = item },
                                label = {
                                    Text(
                                        if (item == VaultMode.EXISTING) {
                                            "Existing vault"
                                        } else {
                                            "Create new vault"
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
                Text("Mode:", style = MaterialTheme.typography.bodySmall)
                Row {
                    SyncMode.entries.forEach { item ->
                        FilterChip(
                            selected = mode == item,
                            onClick = { mode = item },
                            label = { Text(item.name) },
                        )
                    }
                }
                if (mode == SyncMode.TWO_WAY) {
                    Text("On conflict:", style = MaterialTheme.typography.bodySmall)
                    ConflictPolicy.entries.chunked(3).forEach { policies ->
                        Row {
                            policies.forEach { policy ->
                                FilterChip(
                                    selected = conflictPolicy == policy,
                                    onClick = { conflictPolicy = policy },
                                    label = { Text(policy.name) },
                                )
                            }
                        }
                    }
                }
                Text("On delete:", style = MaterialTheme.typography.bodySmall)
                Row {
                    DeletionPolicy.entries.forEach { policy ->
                        FilterChip(
                            selected = deletionPolicy == policy,
                            onClick = { deletionPolicy = policy },
                            label = { Text(policy.name) },
                        )
                    }
                }
                if (deletionPolicy != DeletionPolicy.KEEP_ON_TARGET) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = allowMassDeletion,
                            onCheckedChange = { allowMassDeletion = it },
                        )
                        Text("Allow deleting more than 25% of the files in one run")
                    }
                    Text(
                        "Off by default: runs abort instead of deleting most of a folder, which protects " +
                            "against a folder that looks empty because of a permission or network problem.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text("Save as a preset:", style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = saveSourceAsPreset,
                        onCheckedChange = { saveSourceAsPreset = it },
                    )
                    Text("Source", style = MaterialTheme.typography.bodySmall)
                    if (saveSourceAsPreset) {
                        OutlinedTextField(
                            value = sourcePresetName,
                            onValueChange = { sourcePresetName = it },
                            label = { Text("Preset name") },
                            modifier = Modifier.fillMaxWidth().padding(start = 8.dp),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = saveTargetAsPreset,
                        onCheckedChange = { saveTargetAsPreset = it },
                    )
                    Text("Target", style = MaterialTheme.typography.bodySmall)
                    if (saveTargetAsPreset) {
                        OutlinedTextField(
                            value = targetPresetName,
                            onValueChange = { targetPresetName = it },
                            label = { Text("Preset name") },
                            modifier = Modifier.fillMaxWidth().padding(start = 8.dp),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = scheduleEnabled, onCheckedChange = { scheduleEnabled = it })
                    Text("Schedule periodic runs")
                }
                if (scheduleEnabled) {
                    OutlinedTextField(
                        value = intervalText,
                        onValueChange = { intervalText = it.filter { char -> char.isDigit() } },
                        label = { Text("Interval minutes (min 15)") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = unmeteredOnly, onCheckedChange = { unmeteredOnly = it })
                        Text("Unmetered network only")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (saveSourceAsPreset && sourcePresetName.isNotBlank()) {
                        onSavePreset(source, sourcePresetName)
                    }
                    if (saveTargetAsPreset && targetPresetName.isNotBlank()) {
                        onSavePreset(target, targetPresetName)
                    }
                    onAdd(
                        AddPairRequest(
                            name = name,
                            source = source,
                            target = target,
                            deletionPolicy = deletionPolicy,
                            mode = mode,
                            conflictPolicy = conflictPolicy,
                            schedule = schedule,
                            allowMassDeletion = allowMassDeletion,
                            sourceVault = sourceVault,
                            targetVault = targetVault,
                            vaultMode = vaultMode,
                            sourceVaultPassphrase = sourceVaultPassphrase.text.toString()
                                .ifBlank { null },
                            targetVaultPassphrase = targetVaultPassphrase.text.toString()
                                .ifBlank { null },
                            credentials = runCredentials(sourceCredentials, targetCredentials),
                            saveCredentials = saveCredentials,
                        ),
                    )
                },
                enabled = name.isNotBlank() &&
                    sourceEndpointError == null &&
                    targetEndpointError == null &&
                    sourceCredentialsError == null &&
                    targetCredentialsError == null &&
                    (!sourceVault || sourceVaultPassphrase.text.isNotBlank()) &&
                    (!targetVault || targetVaultPassphrase.text.isNotBlank()) &&
                    (!scheduledCredentialsRequired || saveCredentials),
            ) {
                Text("Add")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
