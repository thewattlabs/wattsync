package wattsync.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R
import wattsync.app.StoredEndpoint
import wattsync.app.StoredPair
import wattsync.app.fileFraction
import wattsync.app.formatBytes
import wattsync.app.middleEllipsize
import wattsync.app.progressCount
import wattsync.app.progressCountText
import wattsync.app.requiresCredentialInput
import wattsync.core.log.RunKind
import wattsync.core.model.SftpAuthMode

/**
 * One pair (§5).
 *
 * It exists because the pair's actions had no home: they sat on the card, four deep, and the card's own state was lost
 * among them. Here the state is the screen, the actions are behind `⋯`, and there is exactly one filled button — the
 * one a person came for.
 */
@Composable
fun PairDetailScreen(
    appViewModel: AppViewModel,
    pair: StoredPair,
    onBrowseFiles: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = appViewModel.activeRun(pair.id)
    val running = active != null
    val owned = appViewModel.ownsRun(pair.id)
    val busyElsewhere = !running && appViewModel.hasRunInProgress()
    val progress = appViewModel.progressFor(pair.id)
    val verifying = active?.mode == RunKind.VERIFY
    val lastRun = appViewModel.lastRunFor(pair.id)
    val source = pair.sourceConfig()
    val target = pair.targetConfig()
    val sourceCredentials = remember(pair.id) { CredentialState() }
    val targetCredentials = remember(pair.id) { CredentialState() }
    var saveCredentials by remember(pair.id) { mutableStateOf(false) }
    var showVerify by remember(pair.id) { mutableStateOf(false) }
    val needsCredentials = source.requiresCredentialInput() || target.requiresCredentialInput()

    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = pair.mode.label(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.wattsync.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StatusPill(pairStatus(pair, running, lastRun, verifying = verifying))
            }
            Text(
                text = pairWhereLine(pair),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.wattsync.muted,
            )

            SurfaceBlock {
                if (running && progress != null) {
                    BandProgress(count = progressCount(progress), fraction = fileFraction(progress))
                }
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (lastRun == null) {
                            stringResource(R.string.status_never_run)
                        } else {
                            stringResource(
                                R.string.detail_counts,
                                lastRun.uploadedFiles + lastRun.downloadedFiles,
                                lastRun.skippedFiles,
                                lastRun.deletedFiles,
                                lastRun.failedFiles,
                            )
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = pair.schedule?.let {
                            stringResource(R.string.pairs_schedule_short, it.intervalMinutes)
                        } ?: stringResource(R.string.pairs_manual_short),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.wattsync.muted,
                    )
                    appViewModel.lastVerifyFor(pair.id)?.let { checked ->
                        Text(
                            text = stringResource(
                                R.string.verify_last_verified,
                                relativeTime(checked.finishedAt),
                                checked.checkedFiles,
                                checked.mismatchedFiles,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.wattsync.muted,
                        )
                    }
                    pair.schedule?.let { schedule ->
                        Text(
                            text = stringResource(R.string.detail_next_run, schedule.intervalMinutes),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.wattsync.muted,
                        )
                    }
                    if (running && progress != null) {
                        val counts = progressCountText(progress)
                        Text(
                            text = stringResource(counts.resId, *counts.args.toTypedArray()),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.wattsync.muted,
                        )
                        progress.currentPath?.let { path ->
                            Text(
                                text = progress.bytesTotal?.let { total ->
                                    stringResource(
                                        R.string.pairs_progress_file_bytes,
                                        middleEllipsize(path),
                                        formatBytes(progress.bytesRead),
                                        formatBytes(total),
                                    )
                                } ?: progress.currentBytes?.let { size ->
                                    stringResource(R.string.pairs_progress_file, middleEllipsize(path), formatBytes(size))
                                } ?: middleEllipsize(path),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.wattsync.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (needsCredentials) {
                CardSurface {
                    if (source.requiresCredentialInput()) {
                        EndpointCredentials(source, sourceCredentials, stringResource(R.string.cred_side_source))
                    }
                    if (target.requiresCredentialInput()) {
                        EndpointCredentials(target, targetCredentials, stringResource(R.string.cred_side_target))
                    }
                    CheckboxRow(
                        label = stringResource(R.string.editor_save_credentials),
                        supporting = stringResource(R.string.editor_save_credentials_help),
                        checked = saveCredentials,
                        onCheckedChange = { saveCredentials = it },
                    )
                }
            }

            if (busyElsewhere) {
                Text(
                    text = stringResource(R.string.pairs_run_running_other),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.wattsync.muted,
                )
            }

            Disclosure(key = "pair-details-${pair.id}") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.pairs_deletes, pair.deletionPolicy.label()),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.wattsync.muted,
                    )
                    Text(
                        text = stringResource(R.string.pairs_conflicts, pair.conflictPolicy.label()),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.wattsync.muted,
                    )
                    if (pair.sourceVault || pair.targetVault) {
                        Text(
                            text = stringResource(R.string.pairs_vault),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.wattsync.muted,
                        )
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.wattsync.card)
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            PrimaryButton(
                text = stringResource(
                    when {
                        owned -> if (verifying) R.string.action_stop_check else R.string.action_cancel
                        running -> if (verifying) R.string.status_checking else R.string.status_running
                        else -> R.string.action_run_now
                    },
                ),
                onClick = {
                    when {
                        owned -> appViewModel.cancelRun()
                        running -> Unit
                        else -> appViewModel.runPair(
                            pair,
                            runCredentials(sourceCredentials, targetCredentials),
                            saveCredentials,
                        )
                    }
                },
                enabled = owned || !running && !busyElsewhere,
                modifier = Modifier.fillMaxWidth().testTag("pair_primary_action"),
            )
            TextButton(
                onClick = { showVerify = true },
                enabled = !running && !busyElsewhere,
                modifier = Modifier.fillMaxWidth().testTag("pair_verify_action"),
            ) {
                Text(text = stringResource(R.string.action_verify))
            }
        }
    }

    if (showVerify) {
        VerifySheet(
            appViewModel = appViewModel,
            pair = pair,
            credentials = runCredentials(sourceCredentials, targetCredentials),
            credentialsEntered = true,
            onDismiss = { showVerify = false },
        )
    }
}

/**
 * The `⋯` of a pair (§4.5): Edit, Pause, Browse files, and the two destructive actions with their confirmations.
 *
 * It lives beside the screen it acts on so the words it uses for pausing and removing stay the ones `SPECS.md` §15 uses
 * for the pair lifecycle.
 */
@Composable
fun PairOverflowAction(
    appViewModel: AppViewModel,
    pair: StoredPair,
    onEdit: () -> Unit,
    onBrowseFiles: () -> Unit,
    onRemoved: () -> Unit,
    onVerify: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var confirmingClear by remember { mutableStateOf(false) }
    var confirmingRemove by remember { mutableStateOf(false) }
    val running = appViewModel.activeRun(pair.id) != null

    Box {
        IconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag("pair_more")) {
            Icon(
                painter = painterResource(R.drawable.ic_more),
                contentDescription = stringResource(R.string.cd_more),
            )
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_edit)) },
                enabled = !running,
                onClick = {
                    menuOpen = false
                    onEdit()
                },
            )
            if (pair.schedule != null) {
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                if (pair.enabled) R.string.action_pause else R.string.action_resume,
                            ),
                        )
                    },
                    onClick = {
                        menuOpen = false
                        appViewModel.setPairEnabled(pair.id, !pair.enabled)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_browse_files)) },
                onClick = {
                    menuOpen = false
                    onBrowseFiles()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_verify)) },
                enabled = !running,
                onClick = {
                    menuOpen = false
                    onVerify()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.pairs_clear_history)) },
                enabled = !running,
                onClick = {
                    menuOpen = false
                    confirmingClear = true
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_remove)) },
                enabled = !running,
                onClick = {
                    menuOpen = false
                    confirmingRemove = true
                },
            )
        }
    }

    if (confirmingClear) {
        ConfirmSheet(
            title = stringResource(R.string.clear_history_title),
            body = stringResource(R.string.clear_history_body, pair.name),
            confirmLabel = stringResource(R.string.clear_history_confirm),
            onConfirm = {
                confirmingClear = false
                appViewModel.clearHistory(pair)
            },
            onDismiss = { confirmingClear = false },
        )
    }

    if (confirmingRemove) {
        ConfirmSheet(
            title = stringResource(R.string.remove_title),
            body = stringResource(R.string.remove_body, pair.name),
            confirmLabel = stringResource(R.string.remove_confirm),
            onConfirm = {
                confirmingRemove = false
                appViewModel.removePair(pair.id)
                onRemoved()
            },
            onDismiss = { confirmingRemove = false },
        )
    }
}

/**
 * The credentials one side needs for a manual run.
 *
 * It reads the same fields the editor does, so a password typed here and a password typed there are the same kind of
 * thing; nothing is stored unless the pair asks for it to be.
 */
@Composable
private fun EndpointCredentials(endpoint: StoredEndpoint, state: CredentialState, side: String) {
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
        wattsync.core.model.BackendType.SMB ->
            SecretField(state.password, stringResource(R.string.cred_password, side))
        wattsync.core.model.BackendType.SFTP -> when (endpoint.authMode) {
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
