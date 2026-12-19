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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import wattsync.core.model.DeletionPolicy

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
            Text("Add backup pair")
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
            onAdd = { name, uri, url, username, policy ->
                appViewModel.addPair(name, uri, url, username, policy)
                showAddDialog = false
            },
        )
    }
}

@Composable
fun PairCard(pair: StoredPair, appViewModel: AppViewModel) {
    var password by remember { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text(pair.name, style = MaterialTheme.typography.titleMedium)
            Text("→ ${pair.targetUrl}", style = MaterialTheme.typography.bodySmall)
            Text("on delete: ${pair.deletionPolicy}", style = MaterialTheme.typography.bodySmall)
            if (pair.username != null) {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password (memory only)") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row {
                Button(
                    onClick = { appViewModel.runPair(pair, password.ifBlank { null }) },
                    enabled = appViewModel.runningPairId.value == null,
                ) {
                    Text(
                        if (appViewModel.runningPairId.value == pair.id) "Running…" else "Run backup",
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
    onAdd: (String, String, String, String?, DeletionPolicy) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var treeUri by remember { mutableStateOf<String?>(null) }
    var url by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var policy by remember { mutableStateOf(DeletionPolicy.KEEP_ON_TARGET) }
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
        title = { Text("Add backup pair") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = { picker.launch(null) }) {
                    Text(if (treeUri == null) "Pick source folder" else "Source folder picked")
                }
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("WebDAV target URL") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Username (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("On source delete:", style = MaterialTheme.typography.bodySmall)
                Row {
                    DeletionPolicy.entries.forEach { p ->
                        FilterChip(
                            selected = policy == p,
                            onClick = { policy = p },
                            label = { Text(p.name) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onAdd(name, treeUri!!, url, username.ifBlank { null }, policy) },
                enabled = name.isNotBlank() && treeUri != null && url.isNotBlank(),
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
