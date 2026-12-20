package wattsync.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.StoredPair
import wattsync.app.VaultMode
import wattsync.app.label
import wattsync.app.requiresCredentialInput

@Composable
fun PairsScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    if (appViewModel.pairs.isEmpty()) {
        Text(
            "No sync pairs yet. Use \"Add sync pair\" to create one.",
            modifier = modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(appViewModel.pairs, key = { it.id }) { pair ->
            PairCard(pair, appViewModel)
        }
    }
}

@Composable
private fun PairCard(pair: StoredPair, appViewModel: AppViewModel) {
    val source = pair.sourceConfig()
    val target = pair.targetConfig()
    val sourceCredentials = remember(pair.id, source) { CredentialState() }
    val targetCredentials = remember(pair.id, target) { CredentialState() }
    var saveCredentials by remember(pair.id) { mutableStateOf(false) }
    var showClearHistoryDialog by remember(pair.id) { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(pair.name, style = MaterialTheme.typography.titleMedium)
            Text(
                "${source.type.label()} ${source.location} → ${target.type.label()} ${target.location}",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "mode: ${pair.mode}, conflicts: ${pair.conflictPolicy}, on delete: ${pair.deletionPolicy}",
                style = MaterialTheme.typography.bodySmall,
            )
            if (pair.sourceVault || pair.targetVault) {
                val sides = buildList {
                    if (pair.sourceVault) add("source")
                    if (pair.targetVault) add("target")
                }
                Text(
                    "Cryptomator vault: ${sides.joinToString(", ")} " +
                        (if (pair.vaultMode == VaultMode.CREATE_NEW) "(created on first run)" else ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            pair.schedule?.let {
                Text(
                    "scheduled every ${it.intervalMinutes} min" +
                        if (it.requireUnmeteredNetwork) " (unmetered only)" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            CredentialFields(source, sourceCredentials, "Source")
            CredentialFields(target, targetCredentials, "Target")
            if (source.requiresCredentialInput() || target.requiresCredentialInput()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = saveCredentials, onCheckedChange = { saveCredentials = it })
                    Text("Save entered credentials in Android Keystore")
                }
            }
            Row {
                Button(
                    onClick = {
                        appViewModel.runPair(
                            pair,
                            runCredentials(sourceCredentials, targetCredentials),
                            saveCredentials,
                        )
                    },
                    enabled = appViewModel.runningPairId.value == null,
                ) {
                    Text(
                        if (appViewModel.runningPairId.value == pair.id) "Running…" else "Run now",
                    )
                }
                TextButton(onClick = { showClearHistoryDialog = true }) {
                    Text("Clear history")
                }
                TextButton(onClick = { appViewModel.removePair(pair.id) }) {
                    Text("Remove")
                }
            }
        }
    }
    if (showClearHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showClearHistoryDialog = false },
            title = { Text("Clear sync history?") },
            text = {
                Text(
                    "This forgets the saved sync state and the transfer log entries of " +
                        "\"${pair.name}\". The next run treats every file as new and copies both " +
                        "sides in full. The deletion guards still apply.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        appViewModel.clearHistory(pair)
                        showClearHistoryDialog = false
                    },
                ) {
                    Text("Clear")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearHistoryDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}
