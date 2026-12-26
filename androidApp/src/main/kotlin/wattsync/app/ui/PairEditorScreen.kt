package wattsync.app.ui

import android.Manifest
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import wattsync.app.hasPort
import wattsync.app.portError
import wattsync.app.requiresCredentialInput
import wattsync.app.requiresInteractiveCode
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SftpAuthMode
import wattsync.core.model.SyncMode

/**
 * The pair editor (§4.6).
 *
 * A single column of sections — Name, Source, Target, Schedule, Advanced — with the sticky `Save` at the bottom. Nothing
 * is invalid before the user has touched it: a freshly opened editor shows no red text and no error border, which is the
 * worst moment the old form had.
 */
@Composable
fun PairEditorScreen(
    appViewModel: AppViewModel,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = appViewModel.editor.value ?: return
    val context = LocalContext.current
    val touched = remember(state) { mutableStateMapOf<String, Boolean>() }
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

    val sourceProblem = endpointError(state.source)
    val targetProblem = endpointError(state.target)
    val sourcePortProblem = if (state.source.type.hasPort()) portError(state.sourcePortText) else null
    val targetPortProblem = if (state.target.type.hasPort()) portError(state.targetPortText) else null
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

    val blockedRes: Int? = when {
        state.name.isBlank() -> R.string.editor_name_error
        nameTaken -> R.string.editor_name_duplicate
        sourceProblem != null -> sourceProblem
        targetProblem != null -> targetProblem
        sourcePortProblem != null -> sourcePortProblem
        targetPortProblem != null -> targetPortProblem
        intervalProblem != null -> intervalProblem
        vaultNeedsPassphrase -> R.string.editor_vault_passphrase_required
        state.scheduleBlockedByTwoFactor -> R.string.editor_blocked_2fa
        sourceCredentialsError != null || targetCredentialsError != null -> R.string.editor_blocked_credentials
        scheduleNeedsSaved && !state.saveCredentials -> R.string.editor_blocked_saved_password
        else -> null
    }
    val canSave = blockedRes == null

    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            FormTextField(
                label = stringResource(R.string.editor_name),
                value = state.name,
                onValueChange = { state.name = it },
                error = if (touched["name"] == true) {
                    when {
                        nameTaken -> stringResource(R.string.editor_name_duplicate)
                        state.name.isBlank() -> stringResource(R.string.editor_name_error)
                        else -> null
                    }
                } else {
                    null
                },
                onFocusLost = { touched["name"] = true },
                testTag = "pair_name",
            )

            SectionHeader(sourceSide)
            EndpointEditor(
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
                onFetchFingerprint = {
                    appViewModel.fetchSftpFingerprint(state.source.location, state.source.port)
                },
                endpointErrorText = if (touched["source"] == true) {
                    sourceProblem?.let { stringResource(it) }
                } else {
                    null
                },
                portErrorText = if (touched["sourcePort"] == true) {
                    sourcePortProblem?.let { stringResource(it) }
                } else {
                    null
                },
                onFieldBlur = { touched["source"] = true },
                onPortBlur = { touched["sourcePort"] = true },
            )
            CredentialFields(
                endpoint = state.source,
                state = state.sourceCredentials,
                side = sourceSide,
                error = if (touched["sourceCredentials"] == true) sourceCredentialsError else null,
                onBlur = { touched["sourceCredentials"] = true },
            )
            ConnectionTestRow(appViewModel) {
                appViewModel.testEndpoint(
                    endpoint = state.source,
                    side = wattsync.app.PairRunner.SOURCE_SIDE,
                    credentials = runCredentials(state.sourceCredentials, state.targetCredentials),
                    vault = state.sourceVault,
                    vaultPassphrase = state.sourcePassphrase.text.toString().ifBlank { null },
                )
            }

            SectionHeader(targetSide)
            EndpointEditor(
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
                onFetchFingerprint = {
                    appViewModel.fetchSftpFingerprint(state.target.location, state.target.port)
                },
                endpointErrorText = if (touched["target"] == true) {
                    targetProblem?.let { stringResource(it) }
                } else {
                    null
                },
                portErrorText = if (touched["targetPort"] == true) {
                    targetPortProblem?.let { stringResource(it) }
                } else {
                    null
                },
                onFieldBlur = { touched["target"] = true },
                onPortBlur = { touched["targetPort"] = true },
            )
            CredentialFields(
                endpoint = state.target,
                state = state.targetCredentials,
                side = targetSide,
                error = if (touched["targetCredentials"] == true) targetCredentialsError else null,
                onBlur = { touched["targetCredentials"] = true },
            )
            ConnectionTestRow(appViewModel) {
                appViewModel.testEndpoint(
                    endpoint = state.target,
                    side = wattsync.app.PairRunner.TARGET_SIDE,
                    credentials = runCredentials(state.sourceCredentials, state.targetCredentials),
                    vault = state.targetVault,
                    vaultPassphrase = state.targetPassphrase.text.toString().ifBlank { null },
                )
            }

            SectionHeader(stringResource(R.string.editor_section_schedule))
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
                FormTextField(
                    label = stringResource(R.string.editor_interval),
                    value = state.intervalText,
                    onValueChange = { state.intervalText = it.filter { char -> char.isDigit() } },
                    error = intervalProblem?.let { stringResource(it) },
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                    onFocusLost = { touched["interval"] = true },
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
            }

            Disclosure(key = "editor-advanced") {
                AdvancedSection(
                    state = state,
                    sourceSide = sourceSide,
                    targetSide = targetSide,
                    scheduleNeedsSaved = scheduleNeedsSaved,
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.wattsync.card)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            blockedRes?.let { FieldError(stringResource(it)) }
            PrimaryButton(
                text = stringResource(R.string.action_save),
                onClick = {
                    if (state.saveAsPreset && state.presetName.isNotBlank()) {
                        appViewModel.savePreset(state.source, state.presetName)
                    }
                    appViewModel.saveEditor()
                    onDone()
                },
                enabled = canSave,
                modifier = Modifier.fillMaxWidth().testTag("pair_save"),
            )
        }
    }
}

/**
 * Everything a pair needs once a month: what happens to files, the deletion guards, the vault flags and the saved
 * credentials. Collapsed by default, so the default view stays short (§2.3, §4.6).
 */
@Composable
private fun AdvancedSection(
    state: wattsync.app.PairEditorState,
    sourceSide: String,
    targetSide: String,
    scheduleNeedsSaved: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FieldLabel(stringResource(R.string.editor_mode))
        OptionGrid(
            options = SyncMode.entries.toList(),
            selected = state.mode,
            onSelect = { state.mode = it },
            label = { mode -> mode.label() },
            columns = 2,
        )
        Text(
            text = state.mode.help(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.wattsync.muted,
        )

        if (state.mode == SyncMode.TWO_WAY) {
            FieldLabel(stringResource(R.string.editor_conflicts))
            OptionGrid(
                options = ConflictPolicy.entries.toList(),
                selected = state.conflictPolicy,
                onSelect = { state.conflictPolicy = it },
                label = { policy -> policy.label() },
                columns = 2,
            )
            if (state.conflictPolicy == ConflictPolicy.MANUAL) {
                Text(
                    text = stringResource(R.string.editor_conflict_manual_warning),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.wattsync.warn,
                )
            }
        }

        FieldLabel(stringResource(R.string.editor_deletes))
        OptionGrid(
            options = DeletionPolicy.entries.toList(),
            selected = state.deletionPolicy,
            onSelect = { state.deletionPolicy = it },
            label = { policy -> policy.label() },
            columns = 1,
        )
        Text(
            text = state.deletionPolicy.help(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.wattsync.muted,
        )
        if (state.deletionPolicy != DeletionPolicy.KEEP_ON_TARGET) {
            CheckboxRow(
                label = stringResource(R.string.editor_allow_mass_deletion),
                supporting = stringResource(R.string.editor_allow_mass_deletion_help),
                checked = state.allowMassDeletion,
                onCheckedChange = { state.allowMassDeletion = it },
            )
        }

        FieldLabel(stringResource(R.string.editor_verify))
        if (state.scheduleEnabled && state.enabled) {
            OptionGrid(
                options = wattsync.app.VerifyCadence.entries.toList(),
                selected = state.verifyCadence,
                onSelect = { cadence -> state.verifyCadence = cadence },
                label = { cadence -> cadence.label() },
                columns = 3,
            )
            Text(
                text = stringResource(R.string.editor_verify_help),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.wattsync.muted,
            )
        } else {
            Text(
                text = stringResource(R.string.editor_verify_needs_schedule),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.wattsync.muted,
            )
        }

        if (scheduleNeedsSaved) {
            CheckboxRow(
                label = stringResource(R.string.editor_save_credentials),
                supporting = stringResource(R.string.editor_save_credentials_help),
                checked = state.saveCredentials,
                onCheckedChange = { state.saveCredentials = it },
            )
        }
        if (state.source.requiresInteractiveCode() || state.target.requiresInteractiveCode()) {
            val which = if (state.source.requiresInteractiveCode()) sourceSide else targetSide
            Text(
                text = stringResource(R.string.editor_schedule_2fa, which),
                style = MaterialTheme.typography.labelMedium,
                color = if (state.scheduleBlockedByTwoFactor) {
                    MaterialTheme.wattsync.danger
                } else {
                    MaterialTheme.wattsync.muted
                },
            )
        }

        VaultBlock(
            label = stringResource(R.string.editor_vault),
            enabled = state.sourceVault,
            onEnabledChange = { state.sourceVault = it },
            passphraseLabel = stringResource(R.string.editor_vault_passphrase),
            passphrase = state.sourcePassphrase,
            createNew = state.vaultCreate,
            onCreateChange = { state.vaultCreate = it },
        )
        VaultBlock(
            label = stringResource(R.string.editor_vault),
            enabled = state.targetVault,
            onEnabledChange = { state.targetVault = it },
            passphraseLabel = stringResource(R.string.editor_vault_passphrase),
            passphrase = state.targetPassphrase,
            createNew = state.vaultCreate,
            onCreateChange = { state.vaultCreate = it },
        )

        CheckboxRow(
            label = stringResource(R.string.editor_save_as_preset, sourceSide),
            checked = state.saveAsPreset,
            onCheckedChange = { state.saveAsPreset = it },
        )
        if (state.saveAsPreset) {
            FormTextField(
                label = stringResource(R.string.editor_preset_name),
                value = state.presetName,
                onValueChange = { state.presetName = it },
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
                text = stringResource(
                    if (test?.running == true) R.string.editor_test_running else R.string.action_test,
                ),
            )
        }
        test?.message?.let {
            Text(
                text = it.asString(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.wattsync.muted,
            )
        }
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
    error: UiText?,
    onBlur: () -> Unit,
) {
    if (endpoint.requiresCredentialInput()) {
        val message = error?.asString()
        when (endpoint.type) {
            BackendType.LOCAL -> Unit
            BackendType.WEBDAV -> SecretField(
                state = state.password,
                label = stringResource(R.string.cred_password, side),
                error = message,
                onFocusLost = onBlur,
            )
            BackendType.FILEN_IO, BackendType.MEGA_IO, BackendType.PROTON_DRIVE -> {
                SecretField(
                    state = state.password,
                    label = stringResource(R.string.cred_password, side),
                    error = message,
                    onFocusLost = onBlur,
                )
                SecretField(
                    state = state.twoFactorCode,
                    label = stringResource(R.string.cred_2fa, side),
                    supporting = stringResource(R.string.cred_2fa_help),
                )
            }
            BackendType.SMB -> SecretField(
                state = state.password,
                label = stringResource(R.string.cred_password, side),
                error = message,
                onFocusLost = onBlur,
            )
            BackendType.SFTP -> when (endpoint.authMode) {
                SftpAuthMode.PASSWORD -> SecretField(
                    state = state.password,
                    label = stringResource(R.string.cred_password, side),
                    error = message,
                    onFocusLost = onBlur,
                )
                SftpAuthMode.PRIVATE_KEY -> {
                    SecretField(
                        state = state.privateKey,
                        label = stringResource(R.string.cred_private_key, side),
                        error = message,
                        onFocusLost = onBlur,
                    )
                    SecretField(
                        state = state.privateKeyPassphrase,
                        label = stringResource(R.string.cred_private_key_passphrase, side),
                    )
                }
            }
        }
    }
}
