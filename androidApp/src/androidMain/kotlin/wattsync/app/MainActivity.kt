package wattsync.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule
import wattsync.core.model.SyncMode

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    WattsyncApp()
                }
            }
        }
    }
}

@Composable
fun WattsyncApp(appViewModel: AppViewModel = viewModel()) {
    var showAddDialog by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("wattsync", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Button(onClick = { showAddDialog = true }) {
            Text("Add sync pair")
        }
        Spacer(Modifier.height(8.dp))
        appViewModel.lastSummary.value?.let { Text(it) }
        appViewModel.errorMessage.value?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(appViewModel.pairs) { pair ->
                PairCard(pair, appViewModel)
            }
            item {
                Spacer(Modifier.height(16.dp))
                Text("Transfer log", style = MaterialTheme.typography.titleMedium)
            }
            items(appViewModel.logEntries) { entry ->
                Text(
                    "${entry.timestamp} ${entry.direction} ${entry.relativePath} ${entry.result}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
    if (showAddDialog) {
        AddPairDialog(
            onDismiss = { showAddDialog = false },
            onAdd = { name, uri, url, username, deletionPolicy, mode, conflictPolicy, schedule,
                sourceVault, targetVault, vaultMode, sourceVaultPassphrase, targetVaultPassphrase ->
                appViewModel.addPair(
                    name, uri, url, username, deletionPolicy, mode, conflictPolicy, schedule,
                    sourceVault, targetVault, vaultMode, sourceVaultPassphrase, targetVaultPassphrase,
                )
                showAddDialog = false
            },
        )
    }
}

@Composable
fun PairCard(pair: StoredPair, appViewModel: AppViewModel) {
    var password by remember { mutableStateOf("") }
    var savePassword by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text(pair.name, style = MaterialTheme.typography.titleMedium)
            Text("→ ${pair.targetUrl}", style = MaterialTheme.typography.bodySmall)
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
            if (pair.username != null) {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("WebDAV password") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(checked = savePassword, onCheckedChange = { savePassword = it })
                    Text("Save WebDAV password in Android Keystore (needed for scheduled runs)")
                }
            }
            Row {
                Button(
                    onClick = { appViewModel.runPair(pair, password.ifBlank { null }, savePassword) },
                    enabled = appViewModel.runningPairId.value == null,
                ) {
                    Text(
                        if (appViewModel.runningPairId.value == pair.id) "Running…" else "Run now",
                    )
                }
                TextButton(onClick = { appViewModel.removePair(pair.id) }) {
                    Text("Remove")
                }
            }
        }
    }
}

@Composable
fun AddPairDialog(
    onDismiss: () -> Unit,
    onAdd: (
        String, String, String, String?, DeletionPolicy, SyncMode, ConflictPolicy, Schedule?,
        Boolean, Boolean, VaultMode, String?, String?,
    ) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var treeUri by remember { mutableStateOf<String?>(null) }
    var url by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var deletionPolicy by remember { mutableStateOf(DeletionPolicy.KEEP_ON_TARGET) }
    var mode by remember { mutableStateOf(SyncMode.BACKUP) }
    var conflictPolicy by remember { mutableStateOf(ConflictPolicy.SOURCE_WINS) }
    var scheduleEnabled by remember { mutableStateOf(false) }
    var intervalText by remember { mutableStateOf("60") }
    var unmeteredOnly by remember { mutableStateOf(true) }
    var sourceVault by remember { mutableStateOf(false) }
    var targetVault by remember { mutableStateOf(false) }
    var vaultMode by remember { mutableStateOf(VaultMode.EXISTING) }
    var sourceVaultPassphrase by remember { mutableStateOf("") }
    var targetVaultPassphrase by remember { mutableStateOf("") }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            treeUri = uri.toString()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add sync pair") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = { picker.launch(null) }) {
                    Text(if (treeUri == null) "Pick local folder" else "Local folder picked")
                }
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(checked = sourceVault, onCheckedChange = { sourceVault = it })
                    Text("Local folder is a Cryptomator vault")
                }
                if (sourceVault) {
                    OutlinedTextField(
                        value = sourceVaultPassphrase,
                        onValueChange = { sourceVaultPassphrase = it },
                        label = { Text("Source vault passphrase") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("WebDAV URL") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("WebDAV username (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(checked = targetVault, onCheckedChange = { targetVault = it })
                    Text("Store target as a Cryptomator vault")
                }
                if (targetVault) {
                    OutlinedTextField(
                        value = targetVaultPassphrase,
                        onValueChange = { targetVaultPassphrase = it },
                        label = { Text("Target vault passphrase") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (sourceVault || targetVault) {
                    Text("Vault passphrases are stored in Android Keystore.", style = MaterialTheme.typography.bodySmall)
                    Text("Vault mode:", style = MaterialTheme.typography.bodySmall)
                    Row {
                        VaultMode.entries.forEach { m ->
                            FilterChip(
                                selected = vaultMode == m,
                                onClick = { vaultMode = m },
                                label = {
                                    Text(if (m == VaultMode.EXISTING) "Existing vault" else "Create new vault")
                                },
                            )
                        }
                    }
                }
                Text("Mode:", style = MaterialTheme.typography.bodySmall)
                Row {
                    SyncMode.entries.forEach { m ->
                        FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.name) })
                    }
                }
                if (mode == SyncMode.TWO_WAY) {
                    Text("On conflict:", style = MaterialTheme.typography.bodySmall)
                    Row {
                        ConflictPolicy.entries.forEach { p ->
                            FilterChip(
                                selected = conflictPolicy == p,
                                onClick = { conflictPolicy = p },
                                label = { Text(p.name) },
                            )
                        }
                    }
                }
                Text("On delete:", style = MaterialTheme.typography.bodySmall)
                Row {
                    DeletionPolicy.entries.forEach { p ->
                        FilterChip(
                            selected = deletionPolicy == p,
                            onClick = { deletionPolicy = p },
                            label = { Text(p.name) },
                        )
                    }
                }
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Switch(checked = scheduleEnabled, onCheckedChange = { scheduleEnabled = it })
                    Text("Schedule periodic runs")
                }
                if (scheduleEnabled) {
                    OutlinedTextField(
                        value = intervalText,
                        onValueChange = { intervalText = it.filter { c -> c.isDigit() } },
                        label = { Text("Interval minutes (min 15)") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(checked = unmeteredOnly, onCheckedChange = { unmeteredOnly = it })
                        Text("Unmetered network only")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val schedule = if (scheduleEnabled) {
                        Schedule(
                            intervalMinutes = (intervalText.toLongOrNull() ?: 60L).coerceAtLeast(15L),
                            requireUnmeteredNetwork = unmeteredOnly,
                        )
                    } else {
                        null
                    }
                    onAdd(
                        name,
                        treeUri!!,
                        url,
                        username.ifBlank { null },
                        deletionPolicy,
                        mode,
                        conflictPolicy,
                        schedule,
                        sourceVault,
                        targetVault,
                        vaultMode,
                        sourceVaultPassphrase.ifBlank { null },
                        targetVaultPassphrase.ifBlank { null },
                    )
                },
                enabled = name.isNotBlank() && treeUri != null && url.isNotBlank() &&
                    (!sourceVault || sourceVaultPassphrase.isNotBlank()) &&
                    (!targetVault || targetVaultPassphrase.isNotBlank()),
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
