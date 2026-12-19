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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import wattsync.core.browse.BrowseFolder
import wattsync.core.browse.FolderBrowser
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule
import wattsync.core.model.SyncMode
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend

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
    val context = LocalContext.current
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            appViewModel.warningMessage.value =
                "Notification permission denied; sync runs will not show progress notifications."
        }
    }
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        androidx.compose.runtime.LaunchedEffect(Unit) {
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.POST_NOTIFICATIONS,
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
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
        appViewModel.warningMessage.value?.let {
            Text(it, color = MaterialTheme.colorScheme.tertiary)
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(appViewModel.pairs, key = { it.id }) { pair ->
                PairCard(pair, appViewModel)
            }
            item {
                Spacer(Modifier.height(16.dp))
                Text("Transfer log", style = MaterialTheme.typography.titleMedium)
            }
            items(
                appViewModel.logEntries,
                key = { "${it.timestamp}-${it.direction}-${it.relativePath}-${it.result}" },
            ) { entry ->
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
            onAdd = {
                appViewModel.addPair(it)
                showAddDialog = false
            },
        )
    }
}

@Composable
fun PairCard(pair: StoredPair, appViewModel: AppViewModel) {
    val source = pair.sourceConfig()
    val target = pair.targetConfig()
    val sourceCredentials = remember { CredentialState() }
    val targetCredentials = remember { CredentialState() }
    var saveCredentials by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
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
            if (source.rootPath.isNotBlank() || target.rootPath.isNotBlank()) {
                val parts = buildList {
                    if (source.rootPath.isNotBlank()) add("source subfolder: ${source.rootPath}")
                    if (target.rootPath.isNotBlank()) add("target subfolder: ${target.rootPath}")
                }
                Text(parts.joinToString(", "), style = MaterialTheme.typography.bodySmall)
            }
            if (pair.exclusions.isNotEmpty()) {
                Text(
                    "excluded: ${pair.exclusions.joinToString(", ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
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
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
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
    onAdd: (AddPairRequest) -> Unit,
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
    var sourceVaultPassphrase by remember { mutableStateOf("") }
    var targetVaultPassphrase by remember { mutableStateOf("") }
    var saveCredentials by remember { mutableStateOf(false) }
    var allowMassDeletion by remember { mutableStateOf(false) }
    var exclusionsText by remember { mutableStateOf("") }
    var pickingSource by remember { mutableStateOf(true) }
    val sourceCredentials = remember { CredentialState() }
    val targetCredentials = remember { CredentialState() }
    val context = LocalContext.current
    var pickerWarning by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            pickerWarning = try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                null
            } catch (e: SecurityException) {
                "This provider does not let wattsync keep access to the folder after a restart. " +
                    "The pair will work until the app is restarted; pick a local folder or a " +
                    "provider that supports persisted access."
            }
            if (pickingSource) {
                source = source.copy(location = uri.toString())
            } else {
                target = target.copy(location = uri.toString())
            }
        }
    }
    var browsing by remember { mutableStateOf<String?>(null) }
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
        sourceCredentials,
        saveCredentials || scheduledCredentialsRequired,
        "Source",
    )
    val targetCredentialsError = credentialsError(
        target,
        targetCredentials,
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
                    onBrowse = { browsing = PairRunner.SOURCE_SIDE },
                )
                pickerWarning?.let {
                    Text(it, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
                }
                sourceEndpointError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                VaultSection(
                    "Source folder is a Cryptomator vault",
                    sourceVault,
                    { sourceVault = it },
                    sourceVaultPassphrase,
                    { sourceVaultPassphrase = it },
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
                    onBrowse = { browsing = PairRunner.TARGET_SIDE },
                )
                targetEndpointError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                VaultSection(
                    "Target is a Cryptomator vault",
                    targetVault,
                    { targetVault = it },
                    targetVaultPassphrase,
                    { targetVaultPassphrase = it },
                    "Target vault passphrase",
                )
                CredentialFields(target, targetCredentials, "Target")
                targetCredentialsError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

                if (source.requiresCredentialInput() || target.requiresCredentialInput()) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(checked = saveCredentials, onCheckedChange = { saveCredentials = it })
                        Text("Save credentials in Android Keystore")
                    }
                }
                browsing?.let { side ->
                    val endpoint = if (side == PairRunner.SOURCE_SIDE) source else target
                    FolderTreeDialog(
                        endpoint = endpoint,
                        side = side,
                        credentials = runCredentials(sourceCredentials, targetCredentials),
                        onDismiss = { browsing = null },
                        onPick = { picked ->
                            if (side == PairRunner.SOURCE_SIDE) {
                                source = source.copy(rootPath = picked)
                            } else {
                                target = target.copy(rootPath = picked)
                            }
                            browsing = null
                        },
                    )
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
                                    Text(if (item == VaultMode.EXISTING) "Existing vault" else "Create new vault")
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
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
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
                OutlinedTextField(
                    value = exclusionsText,
                    onValueChange = { exclusionsText = it },
                    label = { Text("Exclusions (one pattern per line)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = false,
                    minLines = 2,
                )
                Text(
                    "Glob patterns: *.tmp, **/cache/**, build/**. " +
                        "Excluded files are neither synced nor deleted.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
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
                            sourceVaultPassphrase = sourceVaultPassphrase.ifBlank { null },
                            targetVaultPassphrase = targetVaultPassphrase.ifBlank { null },
                            exclusions = exclusionsText.lines()
                                .map { it.trim() }
                                .filter { it.isNotEmpty() },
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
                    (!sourceVault || sourceVaultPassphrase.isNotBlank()) &&
                    (!targetVault || targetVaultPassphrase.isNotBlank()) &&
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

@Composable
private fun EndpointEditor(
    label: String,
    endpoint: StoredEndpoint,
    onChange: (StoredEndpoint) -> Unit,
    onPickLocal: () -> Unit,
    onBrowse: () -> Unit,
) {
    Column {
        Text(label, style = MaterialTheme.typography.titleMedium)
        BackendType.entries.chunked(2).forEach { types ->
            Row {
                types.forEach { type ->
                    FilterChip(
                        selected = endpoint.type == type,
                        onClick = { onChange(defaultEndpoint(type)) },
                        label = { Text(type.label()) },
                    )
                }
            }
        }
        when (endpoint.type) {
            BackendType.LOCAL -> {
                Button(onClick = onPickLocal) {
                    Text(if (endpoint.location.isBlank()) "Pick local folder" else "Local folder selected")
                }
                if (endpoint.location.isNotBlank()) {
                    SubfolderField(
                        endpoint = endpoint,
                        label = "Subfolder within the picked folder (optional)",
                        onChange = onChange,
                        onBrowse = onBrowse,
                    )
                }
            }
            BackendType.WEBDAV -> {
                OutlinedTextField(
                    value = endpoint.location,
                    onValueChange = { onChange(endpoint.copy(location = it)) },
                    label = { Text("WebDAV URL") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text("WebDAV username (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                SubfolderField(
                    endpoint = endpoint,
                    label = "Subfolder on the server (optional)",
                    onChange = onChange,
                    onBrowse = onBrowse,
                )
            }
            BackendType.FILEN_IO -> {
                Text(
                    "Native filen.io API with end-to-end encryption (auth v2/v3).",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text("filen.io email") },
                    modifier = Modifier.fillMaxWidth(),
                )
                SubfolderField(
                    endpoint = endpoint,
                    label = "Root folder (optional)",
                    onChange = onChange,
                    onBrowse = onBrowse,
                )
            }
            BackendType.SFTP -> {
                OutlinedTextField(
                    value = endpoint.location,
                    onValueChange = { onChange(endpoint.copy(location = it)) },
                    label = { Text("SFTP host") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.port.toString(),
                    onValueChange = {
                        onChange(endpoint.copy(port = it.toIntOrNull()?.coerceIn(1, 65535) ?: 22))
                    },
                    label = { Text("SFTP port") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpoint.username.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(username = it.ifBlank { null })) },
                    label = { Text("SFTP username") },
                    modifier = Modifier.fillMaxWidth(),
                )
                SubfolderField(
                    endpoint = endpoint,
                    label = "Remote root folder",
                    onChange = onChange,
                    onBrowse = onBrowse,
                )
                OutlinedTextField(
                    value = endpoint.hostKeyFingerprint.orEmpty(),
                    onValueChange = { onChange(endpoint.copy(hostKeyFingerprint = it.ifBlank { null })) },
                    label = { Text("SHA-256 host key fingerprint (hex)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row {
                    SftpAuthMode.entries.forEach { authMode ->
                        FilterChip(
                            selected = endpoint.authMode == authMode,
                            onClick = { onChange(endpoint.copy(authMode = authMode)) },
                            label = {
                                Text(if (authMode == SftpAuthMode.PASSWORD) "Password" else "Private key")
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SubfolderField(
    endpoint: StoredEndpoint,
    label: String,
    onChange: (StoredEndpoint) -> Unit,
    onBrowse: () -> Unit,
) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        OutlinedTextField(
            value = endpoint.rootPath,
            onValueChange = { onChange(endpoint.copy(rootPath = it)) },
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onBrowse, enabled = endpoint.canBrowse()) {
            Text("Browse…")
        }
    }
}

@Composable
private fun FolderTreeDialog(
    endpoint: StoredEndpoint,
    side: String,
    credentials: RunCredentials,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val context = LocalContext.current
    val runner = remember { PairRunner(context) }
    DisposableEffect(runner) {
        onDispose { runner.close() }
    }
    var directory by remember { mutableStateOf("") }
    var folders by remember { mutableStateOf<List<BrowseFolder>>(emptyList()) }
    var status by remember { mutableStateOf<String?>("Connecting…") }
    var backend by remember { mutableStateOf<Backend?>(null) }

    LaunchedEffect(endpoint, side) {
        status = "Connecting…"
        try {
            backend = runner.openBackend(endpoint, side, credentials)
            status = null
        } catch (e: Exception) {
            status = e.message ?: "Could not open the folder"
        }
    }
    LaunchedEffect(backend, directory) {
        val opened = backend ?: return@LaunchedEffect
        status = "Loading…"
        folders = try {
            FolderBrowser.folders(opened, directory).also { status = null }
        } catch (e: Exception) {
            status = e.message ?: "Could not list the folder"
            emptyList()
        }
        if (status == null && folders.isEmpty()) status = "No subfolders here."
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose a folder") },
        text = {
            Column {
                Text(
                    "Current: ${if (directory.isEmpty()) FolderBrowser.ROOT_LABEL else directory}",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (directory.isNotEmpty()) {
                    TextButton(onClick = { directory = Paths.parent(directory) }) {
                        Text("Up one level")
                    }
                }
                status?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                }
                LazyColumn(modifier = Modifier.height(240.dp)) {
                    items(folders, key = { it.path }) { folder ->
                        TextButton(
                            onClick = { directory = folder.path },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(folder.name)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onPick(directory) }) {
                Text("Sync this folder")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun VaultSection(
    label: String,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    passphrase: String,
    onPassphraseChange: (String) -> Unit,
    passphraseLabel: String,
) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(checked = enabled, onCheckedChange = onEnabledChange)
        Text(label)
    }
    if (enabled) {
        OutlinedTextField(
            value = passphrase,
            onValueChange = onPassphraseChange,
            label = { Text(passphraseLabel) },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun CredentialFields(endpoint: StoredEndpoint, state: CredentialState, side: String) {
    when (endpoint.type) {
        BackendType.LOCAL -> Unit
        BackendType.WEBDAV -> if (endpoint.username != null) {
            OutlinedTextField(
                value = state.password,
                onValueChange = { state.password = it },
                label = { Text("$side WebDAV password") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        BackendType.FILEN_IO -> {
            OutlinedTextField(
                value = state.password,
                onValueChange = { state.password = it },
                label = { Text("$side filen.io password") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = state.twoFactorCode,
                onValueChange = { state.twoFactorCode = it },
                label = { Text("$side 2FA code (manual runs only, not saved)") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        BackendType.SFTP -> when (endpoint.authMode) {
            SftpAuthMode.PASSWORD -> OutlinedTextField(
                value = state.password,
                onValueChange = { state.password = it },
                label = { Text("$side SFTP password") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            SftpAuthMode.PRIVATE_KEY -> {
                OutlinedTextField(
                    value = state.privateKey,
                    onValueChange = { state.privateKey = it },
                    label = { Text("$side SFTP private key (PEM)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = false,
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = state.privateKeyPassphrase,
                    onValueChange = { state.privateKeyPassphrase = it },
                    label = { Text("$side private key passphrase (optional)") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private class CredentialState {
    var password by mutableStateOf("")
    var privateKey by mutableStateOf("")
    var privateKeyPassphrase by mutableStateOf("")
    var twoFactorCode by mutableStateOf("")
}

private fun runCredentials(source: CredentialState, target: CredentialState) = RunCredentials(
    sourcePassword = source.password.ifBlank { null },
    targetPassword = target.password.ifBlank { null },
    sourcePrivateKey = source.privateKey.ifBlank { null },
    targetPrivateKey = target.privateKey.ifBlank { null },
    sourcePrivateKeyPassphrase = source.privateKeyPassphrase.ifBlank { null },
    targetPrivateKeyPassphrase = target.privateKeyPassphrase.ifBlank { null },
    sourceTwoFactorCode = source.twoFactorCode.ifBlank { null },
    targetTwoFactorCode = target.twoFactorCode.ifBlank { null },
)

private fun defaultEndpoint(type: BackendType) = StoredEndpoint(
    type = type,
    location = when (type) {
        BackendType.WEBDAV -> "https://"
        BackendType.FILEN_IO -> "filen.io"
        else -> ""
    },
    rootPath = if (type == BackendType.FILEN_IO || type == BackendType.SFTP) "/" else "",
)

private fun BackendType.label(): String = when (this) {
    BackendType.LOCAL -> "Local"
    BackendType.WEBDAV -> "WebDAV"
    BackendType.FILEN_IO -> "filen.io"
    BackendType.SFTP -> "SFTP"
}

private fun StoredEndpoint.canBrowse(): Boolean = when (type) {
    BackendType.LOCAL -> location.isNotBlank()
    BackendType.WEBDAV -> location.startsWith("https://")
    BackendType.FILEN_IO -> !username.isNullOrBlank()
    BackendType.SFTP -> location.isNotBlank() && !username.isNullOrBlank() &&
        hostKeyFingerprint?.replace(":", "")?.replace(" ", "")?.length == 64
}

private fun StoredEndpoint.requiresCredentialInput(): Boolean = when (type) {
    BackendType.LOCAL -> false
    BackendType.WEBDAV -> username != null
    BackendType.FILEN_IO, BackendType.SFTP -> true
}

private fun StoredEndpoint.requiresSavedCredentials(): Boolean = requiresCredentialInput()

private fun endpointError(endpoint: StoredEndpoint): String? {
    if (endpoint.rootPath.split('/').any { it == ".." }) {
        return "Root path must not contain '..'."
    }
    return when (endpoint.type) {
        BackendType.LOCAL -> if (endpoint.location.isBlank()) "Pick a local folder." else null
        BackendType.WEBDAV -> when {
            endpoint.location.startsWith("https://") -> null
            endpoint.location.startsWith("http://") ->
                "WebDAV credentials and files must not travel over plain HTTP; use an https:// URL."
            else -> "Enter a valid WebDAV HTTPS URL."
        }
        BackendType.FILEN_IO -> if (endpoint.username.isNullOrBlank()) {
            "Enter the filen.io account email."
        } else {
            null
        }
        BackendType.SFTP -> {
            val fingerprint = endpoint.hostKeyFingerprint
                ?.replace(":", "")
                ?.replace(" ", "")
            when {
                endpoint.location.isBlank() -> "Enter the SFTP host."
                endpoint.username.isNullOrBlank() -> "Enter the SFTP username."
                fingerprint == null || fingerprint.length != 64 ||
                    fingerprint.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' } ->
                    "Enter the 64-character SHA-256 host key fingerprint."
                else -> null
            }
        }
    }
}

private fun credentialsError(
    endpoint: StoredEndpoint,
    state: CredentialState,
    required: Boolean,
    side: String,
): String? {
    if (!required) return null
    return when (endpoint.type) {
        BackendType.LOCAL, BackendType.WEBDAV -> null
        BackendType.FILEN_IO -> if (state.password.isBlank()) {
            "$side filen.io password is required."
        } else {
            null
        }
        BackendType.SFTP -> when (endpoint.authMode) {
            SftpAuthMode.PASSWORD -> if (state.password.isBlank()) {
                "$side SFTP password is required."
            } else {
                null
            }
            SftpAuthMode.PRIVATE_KEY -> if (state.privateKey.isBlank()) {
                "$side SFTP private key is required."
            } else {
                null
            }
        }
    }
}
