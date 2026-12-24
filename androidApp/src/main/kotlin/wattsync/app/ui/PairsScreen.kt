package wattsync.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R
import wattsync.app.StoredPair
import wattsync.app.VaultMode
import wattsync.app.folderDisplayName
import wattsync.app.requiresCredentialInput
import wattsync.core.log.RunStatus
import wattsync.core.model.SyncMode

@Composable
fun PairsScreen(
    appViewModel: AppViewModel,
    onCreate: () -> Unit,
    onEdit: (StoredPair) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (appViewModel.pairs.isEmpty()) {
        Column(
            modifier = modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.pairs_empty_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.pairs_empty_body), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onCreate) { Text(stringResource(R.string.action_create_pair)) }
        }
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(appViewModel.pairs, key = { it.id }) { pair ->
            PairCard(pair, appViewModel, onEdit)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PairCard(pair: StoredPair, appViewModel: AppViewModel, onEdit: (StoredPair) -> Unit) {
    val context = LocalContext.current
    val source = pair.sourceConfig()
    val target = pair.targetConfig()
    val sourceCredentials = remember(pair.id) { CredentialState() }
    val targetCredentials = remember(pair.id) { CredentialState() }
    var saveCredentials by remember(pair.id) { mutableStateOf(false) }
    var confirmClear by remember(pair.id) { mutableStateOf(false) }
    var confirmRemove by remember(pair.id) { mutableStateOf(false) }

    val running = appViewModel.runningPairId.value == pair.id
    val busyElsewhere = appViewModel.hasRunInProgress() && !running
    val progress = appViewModel.progress.value?.takeIf { it.pairId == pair.id }
    val lastRun = appViewModel.lastRunFor(pair.id)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = pair.name,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (pair.schedule != null) {
                    SwitchRow(
                        label = stringResource(R.string.editor_enabled),
                        checked = pair.enabled,
                        onCheckedChange = { appViewModel.setPairEnabled(pair.id, it) },
                        modifier = Modifier.weight(1.2f),
                    )
                }
            }

            val sourceName = if (source.type == wattsync.core.model.BackendType.LOCAL) {
                folderDisplayName(context, source.location)
            } else {
                source.location
            }
            Text(
                text = "${source.type.label()} $sourceName → ${target.type.label()} ${target.location}",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = pair.mode.label(),
                style = MaterialTheme.typography.bodySmall,
            )
            if (pair.mode == SyncMode.TWO_WAY) {
                Text(
                    text = stringResource(R.string.pairs_conflicts, pair.conflictPolicy.label()),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                text = stringResource(R.string.pairs_deletes, pair.deletionPolicy.label()),
                style = MaterialTheme.typography.bodySmall,
            )
            if (pair.sourceVault || pair.targetVault) {
                val sides = buildList {
                    if (pair.sourceVault) add(stringResource(R.string.cred_side_source))
                    if (pair.targetVault) add(stringResource(R.string.cred_side_target))
                }
                val created = if (pair.vaultMode == VaultMode.CREATE_NEW) {
                    " (${stringResource(R.string.pairs_vault_created)})"
                } else {
                    ""
                }
                Text(
                    text = stringResource(R.string.pairs_vault_sides, sides.joinToString(", ")) + created,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            pair.schedule?.let { schedule ->
                val parts = buildList {
                    add(stringResource(R.string.pairs_schedule_minutes, schedule.intervalMinutes))
                    if (schedule.requireUnmeteredNetwork) add(stringResource(R.string.pairs_schedule_unmetered))
                    if (schedule.requireCharging) add(stringResource(R.string.pairs_schedule_charging))
                }
                Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            }
            Text(
                text = if (lastRun == null) {
                    stringResource(R.string.pairs_never_run)
                } else {
                    stringResource(
                        R.string.pairs_last_run,
                        "${relativeTime(lastRun.startedAt)} · ${lastRun.status.label()} · " +
                            stringResource(
                                R.string.dash_run_counts,
                                lastRun.uploadedFiles + lastRun.downloadedFiles,
                                lastRun.skippedFiles,
                                lastRun.deletedFiles,
                                lastRun.failedFiles,
                            ),
                    )
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (lastRun != null && lastRun.conflictFiles > 0) {
                Text(
                    text = stringResource(R.string.dash_run_conflicts, lastRun.conflictFiles),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            if (progress != null) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Text(
                    text = progress.currentPath?.let {
                        stringResource(R.string.pairs_progress_current, it)
                    } ?: stringResource(R.string.pairs_running),
                    style = MaterialTheme.typography.bodySmall,
                )
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                Text(
                    text = stringResource(
                        R.string.pairs_progress_counts,
                        progress.copied,
                        progress.deleted,
                        progress.failed,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            if (source.requiresCredentialInput() || target.requiresCredentialInput()) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                EndpointCredentials(source, sourceCredentials, stringResource(R.string.cred_side_source))
                EndpointCredentials(target, targetCredentials, stringResource(R.string.cred_side_target))
                CheckboxRow(
                    label = stringResource(R.string.editor_save_credentials),
                    supporting = stringResource(R.string.editor_save_credentials_help),
                    checked = saveCredentials,
                    onCheckedChange = { saveCredentials = it },
                )
            }

            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (running) {
                    OutlinedButton(onClick = { appViewModel.cancelRun() }) {
                        Text(stringResource(R.string.action_cancel_run))
                    }
                } else {
                    Button(
                        onClick = {
                            appViewModel.runPair(
                                pair,
                                runCredentials(sourceCredentials, targetCredentials),
                                saveCredentials,
                            )
                        },
                        enabled = !busyElsewhere,
                    ) {
                        Text(stringResource(R.string.action_run_now))
                    }
                }
                TextButton(onClick = { onEdit(pair) }, enabled = !running) {
                    Text(stringResource(R.string.action_edit))
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { confirmClear = true }, enabled = !running) {
                    Text(stringResource(R.string.pairs_clear_history))
                }
                TextButton(onClick = { confirmRemove = true }, enabled = !running) {
                    Text(stringResource(R.string.action_remove))
                }
            }
            if (busyElsewhere) {
                Text(
                    text = stringResource(R.string.pairs_run_running_other),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.clear_history_title)) },
            text = { Text(stringResource(R.string.clear_history_body, pair.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        appViewModel.clearHistory(pair)
                        confirmClear = false
                    },
                ) { Text(stringResource(R.string.clear_history_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(R.string.remove_title)) },
            text = { Text(stringResource(R.string.remove_body, pair.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        appViewModel.removePair(pair.id)
                        confirmRemove = false
                    },
                ) { Text(stringResource(R.string.remove_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun EndpointCredentials(
    endpoint: wattsync.app.StoredEndpoint,
    state: CredentialState,
    side: String,
) {
    when (endpoint.type) {
        wattsync.core.model.BackendType.LOCAL -> Unit
        wattsync.core.model.BackendType.WEBDAV -> if (endpoint.username != null) {
            SecretField(state.password, stringResource(R.string.cred_password, side))
        }
        wattsync.core.model.BackendType.FILEN_IO,
        wattsync.core.model.BackendType.MEGA_IO,
        wattsync.core.model.BackendType.PROTON_DRIVE,
        -> {
            SecretField(state.password, stringResource(R.string.cred_password, side))
            SecretField(
                state = state.twoFactorCode,
                label = stringResource(R.string.cred_2fa, side),
                supporting = stringResource(R.string.cred_2fa_help),
            )
        }
        wattsync.core.model.BackendType.SFTP -> when (endpoint.authMode) {
            wattsync.core.model.SftpAuthMode.PASSWORD ->
                SecretField(state.password, stringResource(R.string.cred_password, side))
            wattsync.core.model.SftpAuthMode.PRIVATE_KEY -> {
                SecretField(state.privateKey, stringResource(R.string.cred_private_key, side))
                SecretField(
                    state = state.privateKeyPassphrase,
                    label = stringResource(R.string.cred_private_key_passphrase, side),
                )
            }
        }
    }
}
