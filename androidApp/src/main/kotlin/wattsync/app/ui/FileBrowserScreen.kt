package wattsync.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import wattsync.app.AppViewModel
import wattsync.app.BrowserNode
import wattsync.app.FileBrowserViewModel
import wattsync.app.PairRunner
import wattsync.app.R
import wattsync.app.StoredPair
import wattsync.app.formatBytes
import wattsync.app.formatTimestamp

@Composable
fun FileBrowserScreen(
    appViewModel: AppViewModel,
    modifier: Modifier = Modifier,
    browser: FileBrowserViewModel = viewModel(),
) {
    val side = browser.currentSide.value
    if (side == null) {
        PairPicker(appViewModel, browser, modifier)
        return
    }
    var details by remember { mutableStateOf<BrowserNode?>(null) }
    val path = browser.currentPath.value

    BackHandler {
        if (path.isEmpty()) browser.close() else browser.goUp()
    }

    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "${browser.currentPairName.value.orEmpty()} · " +
                        if (side == PairRunner.SOURCE_SIDE) {
                            stringResource(R.string.files_source)
                        } else {
                            stringResource(R.string.files_target)
                        },
                    style = MaterialTheme.typography.titleSmall,
                )
                Breadcrumbs(path) { target -> browser.openDirectory(target) }
            }
            val pair = appViewModel.pairs.firstOrNull { it.id == browser.currentPairId.value }
            TextButton(
                onClick = { if (pair != null) browser.switchSide(pair) },
                enabled = pair != null,
            ) {
                Text(
                    stringResource(
                        if (side == PairRunner.SOURCE_SIDE) R.string.files_target else R.string.files_source,
                    ),
                )
            }
            TextButton(onClick = { browser.close() }) {
                Text(stringResource(R.string.action_close))
            }
        }
        OutlinedTextField(
            value = browser.searchQuery.value,
            onValueChange = { browser.search(it) },
            label = { Text(stringResource(R.string.files_search)) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            singleLine = true,
        )
        browser.errorMessage.value?.let {
            Text(
                text = it.asString(),
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (browser.isLoading.value) {
            CircularProgressIndicator(Modifier.padding(16.dp))
        }
        if (browser.searchQuery.value.isNotBlank()) {
            EntryList(
                entries = browser.searchResults.map {
                    BrowserNode(
                        path = it.path,
                        name = it.path.substringAfterLast('/'),
                        isDirectory = it.isDirectory,
                        sizeBytes = it.sizeBytes,
                        modifiedAtEpochMillis = it.modifiedAtEpochMillis,
                    )
                },
                onOpenDirectory = { target -> browser.openDirectory(target) },
                onShowDetails = { details = it },
                emptyText = stringResource(R.string.files_no_match, browser.searchQuery.value),
            )
            return@Column
        }
        EntryList(
            entries = browser.entries.toList(),
            onOpenDirectory = { target -> browser.openDirectory(target) },
            onShowDetails = { details = it },
            emptyText = stringResource(R.string.files_empty_folder),
        )
    }

    details?.let { node ->
        AlertDialog(
            onDismissRequest = { details = null },
            title = { Text(stringResource(R.string.files_details_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.files_details_path, node.path))
                    node.sizeBytes?.let {
                        Text(stringResource(R.string.files_details_size, formatBytes(it)))
                    }
                    node.modifiedAtEpochMillis?.let {
                        Text(
                            stringResource(
                                R.string.files_details_modified,
                                formatTimestamp(kotlin.time.Instant.fromEpochMilliseconds(it)),
                            ),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { details = null }) { Text(stringResource(R.string.action_close)) }
            },
        )
    }
}

@Composable
private fun Breadcrumbs(path: String, onOpen: (String) -> Unit) {
    val segments = path.split('/').filter { it.isNotEmpty() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.files_root),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.clickable { onOpen("") },
        )
        var accumulated = ""
        segments.forEach { segment ->
            accumulated = if (accumulated.isEmpty()) segment else "$accumulated/$segment"
            Text(" / ", style = MaterialTheme.typography.bodySmall)
            val target = accumulated
            Text(
                text = segment,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.clickable { onOpen(target) },
            )
        }
    }
}

@Composable
private fun PairPicker(
    appViewModel: AppViewModel,
    browser: FileBrowserViewModel,
    modifier: Modifier = Modifier,
) {
    if (appViewModel.pairs.isEmpty()) {
        Column(modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.files_empty_pairs_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.files_empty_pairs_body), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text(stringResource(R.string.files_pick_pair), style = MaterialTheme.typography.titleMedium)
        }
        items(appViewModel.pairs, key = { it.id }) { pair: StoredPair ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = pair.name,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { browser.open(pair, PairRunner.SOURCE_SIDE) }) {
                        Text(stringResource(R.string.files_source))
                    }
                    TextButton(onClick = { browser.open(pair, PairRunner.TARGET_SIDE) }) {
                        Text(stringResource(R.string.files_target))
                    }
                }
            }
        }
    }
}

@Composable
private fun EntryList(
    entries: List<BrowserNode>,
    onOpenDirectory: (String) -> Unit,
    onShowDetails: (BrowserNode) -> Unit,
    emptyText: String,
) {
    if (entries.isEmpty()) {
        Text(
            text = emptyText,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(entries, key = { it.path }) { entry ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (entry.isDirectory) onOpenDirectory(entry.path) else onShowDetails(entry)
                    }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(
                        if (entry.isDirectory) R.drawable.ic_folder else R.drawable.ic_document,
                    ),
                    contentDescription = stringResource(
                        if (entry.isDirectory) R.string.cd_folder else R.string.cd_file,
                    ),
                )
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                    val meta = buildList {
                        if (!entry.isDirectory) entry.sizeBytes?.let { add(formatBytes(it)) }
                        entry.modifiedAtEpochMillis?.let {
                            add(
                                stringResource(
                                    R.string.files_modified,
                                    formatTimestamp(kotlin.time.Instant.fromEpochMilliseconds(it)),
                                ),
                            )
                        }
                    }
                    if (meta.isNotEmpty()) {
                        Text(meta.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
