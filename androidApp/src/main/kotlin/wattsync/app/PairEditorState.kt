package wattsync.app

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import wattsync.app.ui.CredentialState
import wattsync.app.ui.runCredentials
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule
import wattsync.core.model.SyncMode

/**
 * The pair editor's form, held by the view model rather than by the composition.
 *
 * That is what makes a half-filled form survive a rotation: a `remember` in the editor would be discarded with the
 * activity and the user would come back to an empty form, or to none at all. It also keeps the typed secrets in one
 * place that is cleared the moment the editor closes.
 */
class PairEditorState {

    var id by mutableStateOf<String?>(null)
    var name by mutableStateOf("")
    var source by mutableStateOf(StoredEndpoint())
    var target by mutableStateOf(defaultEndpoint(BackendType.WEBDAV))
    var mode by mutableStateOf(SyncMode.BACKUP)
    var conflictPolicy by mutableStateOf(ConflictPolicy.SOURCE_WINS)
    var deletionPolicy by mutableStateOf(DeletionPolicy.KEEP_ON_TARGET)
    var allowMassDeletion by mutableStateOf(false)
    var enabled by mutableStateOf(true)
    var scheduleEnabled by mutableStateOf(false)
    var intervalText by mutableStateOf("60")
    var unmeteredOnly by mutableStateOf(true)
    var requireCharging by mutableStateOf(false)
    var verifyCadence by mutableStateOf(VerifyCadence.OFF)
    var sourcePortText by mutableStateOf("22")
    var targetPortText by mutableStateOf("22")
    var sourceVault by mutableStateOf(false)
    var targetVault by mutableStateOf(false)
    var vaultCreate by mutableStateOf(false)
    var saveCredentials by mutableStateOf(false)
    var saveAsPreset by mutableStateOf(false)
    var presetName by mutableStateOf("")

    val sourcePassphrase = TextFieldState()
    val targetPassphrase = TextFieldState()
    val sourceCredentials = CredentialState()
    val targetCredentials = CredentialState()

    val needsInteractiveCode: Boolean
        get() = source.requiresInteractiveCode() || target.requiresInteractiveCode()

    val scheduleBlockedByTwoFactor: Boolean
        get() = scheduleEnabled && needsInteractiveCode

    fun toRequest(): AddPairRequest = AddPairRequest(
        name = name,
        source = source,
        target = target,
        deletionPolicy = deletionPolicy,
        mode = mode,
        conflictPolicy = conflictPolicy,
        schedule = if (scheduleEnabled) {
            Schedule(
                intervalMinutes = intervalText.trim().toLongOrNull() ?: MIN_INTERVAL_MINUTES,
                requireUnmeteredNetwork = unmeteredOnly,
                requireCharging = requireCharging,
                verifyIntervalDays = if (verifyCadence == VerifyCadence.OFF) null else verifyCadence.days,
            )
        } else {
            null
        },
        sourceVault = sourceVault,
        targetVault = targetVault,
        vaultMode = if (vaultCreate) VaultMode.CREATE_NEW else VaultMode.EXISTING,
        sourceVaultPassphrase = sourcePassphrase.text.toString().ifBlank { null },
        targetVaultPassphrase = targetPassphrase.text.toString().ifBlank { null },
        allowMassDeletion = allowMassDeletion,
        credentials = runCredentials(sourceCredentials, targetCredentials),
        saveCredentials = saveCredentials,
        enabled = enabled,
        id = id,
    )

    companion object {
        fun from(pair: StoredPair?): PairEditorState = PairEditorState().also { state ->
            if (pair == null) return@also
            state.id = pair.id
            state.name = pair.name
            state.source = pair.sourceConfig()
            state.target = pair.targetConfig()
            state.mode = pair.mode
            state.conflictPolicy = pair.conflictPolicy
            state.deletionPolicy = pair.deletionPolicy
            state.allowMassDeletion = pair.allowMassDeletion
            state.enabled = pair.enabled
            state.scheduleEnabled = pair.schedule != null
            state.sourcePortText = state.source.port.toString()
            state.targetPortText = state.target.port.toString()
            state.sourceVault = pair.sourceVault
            state.targetVault = pair.targetVault
            state.vaultCreate = pair.vaultMode == VaultMode.CREATE_NEW
            pair.schedule?.let { schedule ->
                state.intervalText = schedule.intervalMinutes.toString()
                state.unmeteredOnly = schedule.requireUnmeteredNetwork
                state.requireCharging = schedule.requireCharging
                state.verifyCadence = VerifyCadence.of(schedule.verifyIntervalDays)
            }
        }
    }
}

data class ConnectionTestState(val running: Boolean, val message: wattsync.app.ui.UiText? = null)

data class FingerprintState(
    val running: Boolean,
    val fingerprint: String? = null,
    val message: wattsync.app.ui.UiText? = null,
)
