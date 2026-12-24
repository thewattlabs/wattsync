package wattsync.app.ui

import android.Manifest
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R
import wattsync.app.StoredEndpoint
import wattsync.app.credentialsError
import wattsync.app.endpointError
import wattsync.app.intervalError
import wattsync.app.portError
import wattsync.app.requiresCredentialInput
import wattsync.app.requiresInteractiveCode
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SftpAuthMode
import wattsync.core.model.SyncMode

@Composable
fun PairEditorScreen(
    appViewModel: AppViewModel,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = appViewModel.editor.value ?: return
    val context = LocalContext.current
    var pickingSource by remember { mutableStateOf(true) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            val changed = state.source.copy(location = uri.toString())
            if (pickingSource) state.source = changed else state.target = changed
        }
    }
    val notifications = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    val sourceSide = stringResource(R.string.cred_side_source)
    val targetSide = stringResource(R.string.cred_side_target)

    val sourceError = endpointError(state.source)
    val targetError = endpointError(state.target)
    val sourcePortError = if (state.source.type == BackendType.SFTP) portError(state.sourcePortText) else null
    val targetPortError = if (state.target.type == BackendType.SFTP) portError(state.targetPortText) else null
    val intervalProblem = if (state.scheduleEnabled) intervalError(state.intervalText) else null
    val scheduleNeedsSaved = state.scheduleEnabled &&
        (state.source.requiresCredentialInput() || state.target.requiresCredentialInput())
    val sourceCredentialsError = credentialsError(
        state.source,
        state.sourceCredentials.password.text.toString(),
        state.sourceCredentials.privateKey.text.toString(),
        scheduleNeedsSaved,
        sourceSide,
    )
    val targetCredentialsError = credentialsError(
        state.target,
        state.targetCredentials.password.text.toString(),
        state.targetCredentials.privateKey.text.toString(),
        scheduleNeedsSaved,
        targetSide,
    )
    val nameTaken = appViewModel.pairs.any {
        it.id != state.id && it.name.equals(state.name.trim(), ignoreCase = true)
    }
    val vaultNeedsPassphrase = (state.sourceVault && state.sourcePassphrase.text.isBlank() && state.id == null) ||
        (state.targetVault && state.targetPassphrase.text.isBlank() && state.id == null)
    val canSave = state.name.isNotBlank() &&
        !nameTaken &&
        sourceError == null &&
        targetError == null &&
        sourcePortError == null &&
        targetPortError == null &&
        intervalProblem == null &&
        sourceCredentialsError == null &&
        targetCredentialsError == null &&
        !state.scheduleBlockedByTwoFactor &&
        !vaultNeedsPassphrase &&
        (!scheduleNeedsSaved || state.saveCredentials)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = state.name,
            onValueChange = { state.name = it },
            label = { Text(stringResource(R.string.editor_name)) },
            isError = nameTaken || state.name.isBlank(),
            supportingText = {
                when {
                    nameTaken -> Text(stringResource(R.string.editor_name_duplicate))
                    state.name.isBlank() -> Text(stringResource(R.string.editor_name_error))
                }
            },
            modifier = Modifier.fillMaxWidth().testTag("pair_name"),
            singleLine = true,
        )

        SectionLabel(stringResource(R.string.editor_section_endpoints))

        EndpointEditor(
            label = sourceSide,
            endpoint = state.source,
            onChange = { state.source = it },
            onPickLocal = {
                pickingSource = true
                picker.launch(null)
            },
            presets = appViewModel.presets,
            portText = state.sourcePortText,
            onPortTextChange = { state.sourcePortText = it },
            fingerprintState = appViewModel.fingerprintFetch.value,
            onFetchFingerprint = { appViewModel.fetchSftpFingerprint(state.source.location, state.source.port) },
        )
        ResFieldError(sourcePortError)
        ResFieldError(sourceError)
        VaultBlock(
            label = stringResource(R.string.editor_vault),
            enabled = state.sourceVault,
            onEnabledChange = { state.sourceVault = it },
            passphraseLabel = stringResource(R.string.editor_vault_passphrase),
            passphrase = state.sourcePassphrase,
            createNew = state.vaultCreate,
            onCreateChange = { state.vaultCreate = it },
        )
        CredentialFields(state.source, state.sourceCredentials, sourceSide)
        TextFieldError(sourceCredentialsError)
        ConnectionTestRow(appViewModel) {
            appViewModel.testEndpoint(
                endpoint = state.source,
                side = wattsync.app.PairRunner.SOURCE_SIDE,
                credentials = runCredentials(state.sourceCredentials, state.targetCredentials),
                vault = state.sourceVault,
                vaultPassphrase = state.sourcePassphrase.text.toString().ifBlank { null },
            )
        }

        SectionLabel(targetSide)
        EndpointEditor(
            label = targetSide,
            endpoint = state.target,
            onChange = { state.target = it },
            onPickLocal = {
                pickingSource = false
                picker.launch(null)
            },
            presets = appViewModel.presets,
            portText = state.targetPortText,
            onPortTextChange = { state.targetPortText = it },
            fingerprintState = appViewModel.fingerprintFetch.value,
            onFetchFingerprint = { appViewModel.fetchSftpFingerprint(state.target.location, state.target.port) },
        )
        ResFieldError(targetPortError)
        ResFieldError(targetError)
        VaultBlock(
            label = stringResource(R.string.editor_vault),
            enabled = state.targetVault,
            onEnabledChange = { state.targetVault = it },
            passphraseLabel = stringResource(R.string.editor_vault_passphrase),
            passphrase = state.targetPassphrase,
            createNew = state.vaultCreate,
            onCreateChange = { state.vaultCreate = it },
        )
        CredentialFields(state.target, state.targetCredentials, targetSide)
        TextFieldError(targetCredentialsError)
        ConnectionTestRow(appViewModel) {
            appViewModel.testEndpoint(
                endpoint = state.target,
                side = wattsync.app.PairRunner.TARGET_SIDE,
                credentials = runCredentials(state.sourceCredentials, state.targetCredentials),
                vault = state.targetVault,
                vaultPassphrase = state.targetPassphrase.text.toString().ifBlank { null },
            )
        }

        SectionLabel(stringResource(R.string.editor_section_policies))
        Text(stringResource(R.string.editor_mode), style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SyncMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.mode == mode,
                    onClick = { state.mode = mode },
                    label = { Text(mode.label()) },
                )
            }
        }
        Text(state.mode.help(), style = MaterialTheme.typography.bodySmall)

        if (state.mode == SyncMode.TWO_WAY) {
            Text(stringResource(R.string.editor_conflicts), style = MaterialTheme.typography.bodySmall)
            Column {
                ConflictPolicy.entries.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { policy ->
                            FilterChip(
                                selected = state.conflictPolicy == policy,
                                onClick = { state.conflictPolicy = policy },
                                label = { Text(policy.label()) },
                            )
                        }
                    }
                }
            }
            if (state.conflictPolicy == ConflictPolicy.MANUAL) {
                Text(
                    stringResource(R.string.editor_conflict_manual_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        Text(stringResource(R.string.editor_deletes), style = MaterialTheme.typography.bodySmall)
        Column {
            DeletionPolicy.entries.forEach { policy ->
                FilterChip(
                    selected = state.deletionPolicy == policy,
                    onClick = { state.deletionPolicy = policy },
                    label = { Text(policy.label()) },
                    modifier = Modifier.padding(end = 8.dp, bottom = 4.dp),
                )
            }
        }
        Text(state.deletionPolicy.help(), style = MaterialTheme.typography.bodySmall)
        if (state.deletionPolicy != DeletionPolicy.KEEP_ON_TARGET) {
            CheckboxRow(
                label = stringResource(R.string.editor_allow_mass_deletion),
                supporting = stringResource(R.string.editor_allow_mass_deletion_help),
                checked = state.allowMassDeletion,
                onCheckedChange = { state.allowMassDeletion = it },
            )
        }

        SectionLabel(stringResource(R.string.editor_section_schedule))
        SwitchRow(
            label = stringResource(R.string.editor_enabled),
            supporting = stringResource(R.string.editor_enabled_help),
            checked = state.enabled,
            onCheckedChange = { state.enabled = it },
        )
        SwitchRow(
            label = stringResource(R.string.editor_schedule),
            checked = state.scheduleEnabled,
            onCheckedChange = { enabled ->
                state.scheduleEnabled = enabled
                if (enabled && !appViewModel.notificationsAllowed()) {
                    notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
        )
        if (state.scheduleEnabled) {
            OutlinedTextField(
                value = state.intervalText,
                onValueChange = { state.intervalText = it.filter { char -> char.isDigit() } },
                label = { Text(stringResource(R.string.editor_interval)) },
                isError = intervalProblem != null,
                supportingText = intervalProblem?.let { { Text(stringResource(it)) } },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            CheckboxRow(
                label = stringResource(R.string.editor_unmetered),
                checked = state.unmeteredOnly,
                onCheckedChange = { state.unmeteredOnly = it },
            )
            CheckboxRow(
                label = stringResource(R.string.editor_charging),
                checked = state.requireCharging,
                onCheckedChange = { state.requireCharging = it },
            )
            if (state.scheduleBlockedByTwoFactor) {
                val which = if (state.source.requiresInteractiveCode()) sourceSide else targetSide
                Text(
                    stringResource(R.string.editor_schedule_2fa, which),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        SectionLabel(stringResource(R.string.editor_section_credentials))
        if (state.source.requiresCredentialInput() || state.target.requiresCredentialInput()) {
            CheckboxRow(
                label = stringResource(R.string.editor_save_credentials),
                supporting = stringResource(R.string.editor_save_credentials_help),
                checked = state.saveCredentials,
                onCheckedChange = { state.saveCredentials = it },
            )
        }
        if (scheduleNeedsSaved && !state.saveCredentials) {
            Text(
                stringResource(R.string.editor_save_credentials_help),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        CheckboxRow(
            label = stringResource(R.string.editor_save_as_preset, sourceSide),
            checked = state.saveAsPreset,
            onCheckedChange = { state.saveAsPreset = it },
        )
        if (state.saveAsPreset) {
            OutlinedTextField(
                value = state.presetName,
                onValueChange = { state.presetName = it },
                label = { Text(stringResource(R.string.editor_preset_name)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            Button(
                onClick = {
                    if (state.saveAsPreset && state.presetName.isNotBlank()) {
                        appViewModel.savePreset(state.source, state.presetName)
                    }
                    appViewModel.saveEditor()
                    onDone()
                },
                enabled = canSave,
                modifier = Modifier.testTag("pair_save"),
            ) { Text(stringResource(R.string.action_save)) }
            OutlinedButton(onClick = onDone) { Text(stringResource(R.string.action_cancel)) }
        }
        if (vaultNeedsPassphrase) {
            Text(
                stringResource(R.string.editor_vault_passphrase_required),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun ConnectionTestRow(appViewModel: AppViewModel, onTest: () -> Unit) {
    val test = appViewModel.connectionTest.value
    Column {
        TextButton(onClick = onTest, enabled = test?.running != true) {
            Text(
                stringResource(
                    if (test?.running == true) R.string.editor_test_running else R.string.action_test,
                ),
            )
        }
        test?.message?.let {
            Text(it.asString(), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ResFieldError(error: Int?) {
    if (error != null) {
        Text(
            stringResource(error),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun TextFieldError(error: UiText?) {
    if (error != null) {
        Text(
            error.asString(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun VaultBlock(
    label: String,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    passphraseLabel: String,
    passphrase: androidx.compose.foundation.text.input.TextFieldState,
    createNew: Boolean,
    onCreateChange: (Boolean) -> Unit,
) {
    CheckboxRow(label = label, checked = enabled, onCheckedChange = onEnabledChange)
    if (enabled) {
        SecretField(passphrase, passphraseLabel)
        CheckboxRow(
            label = stringResource(R.string.editor_vault_create),
            supporting = stringResource(R.string.editor_vault_create_help),
            checked = createNew,
            onCheckedChange = onCreateChange,
        )
    }
}

@Composable
private fun CredentialFields(
    endpoint: StoredEndpoint,
    state: CredentialState,
    side: String,
) {
    when (endpoint.type) {
        BackendType.LOCAL -> Unit
        BackendType.WEBDAV -> if (endpoint.username != null) {
            SecretField(state.password, stringResource(R.string.cred_password, side))
        }
        BackendType.FILEN_IO, BackendType.MEGA_IO, BackendType.PROTON_DRIVE -> {
            SecretField(state.password, stringResource(R.string.cred_password, side))
            SecretField(
                state = state.twoFactorCode,
                label = stringResource(R.string.cred_2fa, side),
                supporting = stringResource(R.string.cred_2fa_help),
            )
        }
        BackendType.SFTP -> when (endpoint.authMode) {
            SftpAuthMode.PASSWORD -> SecretField(state.password, stringResource(R.string.cred_password, side))
            SftpAuthMode.PRIVATE_KEY -> {
                SecretField(state.privateKey, stringResource(R.string.cred_private_key, side))
                SecretField(
                    state = state.privateKeyPassphrase,
                    label = stringResource(R.string.cred_private_key_passphrase, side),
                )
            }
        }
    }
}
