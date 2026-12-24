package wattsync.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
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

/**
 * One pair's files, read-only (§5).
 *
 * It is reached from the pair it belongs to, so the pair is implied rather than chosen from a tab: browsing is a look at
 * one side of something, not a destination of its own. Browsing never writes and never creates a vault.
 */
@Composable
fun FileBrowserScreen(
    appViewModel: AppViewModel,
    pair: StoredPair,
    initialSide: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    browser: FileBrowserViewModel = viewModel(),
) {
    var details by remember { mutableStateOf<BrowserNode?>(null) }
    var pairMenuOpen by remember { mutableStateOf(false) }
    val path = browser.currentPath.value
    val side = browser.currentSide.value ?: initialSide

    LaunchedEffect(pair.id, initialSide) { browser.open(pair, initialSide) }

    BackHandler {
        if (path.isEmpty()) {
            browser.close()
            onClose()
        } else {
            browser.goUp()
        }
    }

    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Breadcrumbs(path) { target -> browser.openDirectory(target) }
            }
            TextButton(onClick = { browser.switchSide(pair) }) {
                Text(
                    stringResource(
                        if (side == PairRunner.SOURCE_SIDE) R.string.files_target else R.string.files_source,
                    ),
                )
            }
            Box {
                TextButton(onClick = { pairMenuOpen = true }) {
                    Text(stringResource(R.string.files_switch_pair))
                }
                DropdownMenu(expanded = pairMenuOpen, onDismissRequest = { pairMenuOpen = false }) {
                    appViewModel.pairs.forEach { other ->
                        DropdownMenuItem(
                            text = { Text(other.name) },
                            onClick = {
                                pairMenuOpen = false
                                browser.open(other, PairRunner.SOURCE_SIDE)
                            },
                        )
                    }
                }
            }
        }

        OutlinedTextField(
            value = browser.searchQuery.value,
            onValueChange = { browser.search(it) },
            placeholder = { Text(stringResource(R.string.files_search)) },
            keyboardOptions = KeyboardOptions.Default,
            shape = WattsyncShapes.control,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            singleLine = true,
        )

        browser.errorMessage.value?.let { message ->
            Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                WarningBanner(message.asString())
            }
        }

        if (browser.isLoading.value && browser.entries.isEmpty() && browser.searchQuery.value.isBlank()) {
            SkeletonRows(rows = 5, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
            return@Column
        }

        if (browser.searchQuery.value.isNotBlank()) {
            EntryList(
                entries = browser.searchResults.map { result ->
                    BrowserNode(
                        path = result.path,
                        name = result.path.substringAfterLast('/'),
                        isDirectory = result.isDirectory,
                        sizeBytes = result.sizeBytes,
                        modifiedAtEpochMillis = result.modifiedAtEpochMillis,
                    )
                },
                onOpenDirectory = { target -> browser.openDirectory(target) },
                onShowDetails = { details = it },
                emptyTitle = stringResource(R.string.files_no_match, browser.searchQuery.value),
                emptyBody = stringResource(R.string.files_no_match_body),
            )
            return@Column
        }

        EntryList(
            entries = browser.entries.toList(),
            onOpenDirectory = { target -> browser.openDirectory(target) },
            onShowDetails = { details = it },
            emptyTitle = stringResource(R.string.files_empty_folder_named, folderName(pair, side)),
            emptyBody = stringResource(R.string.files_empty_folder_body),
        )
    }

    details?.let { node ->
        DetailSheet(title = node.name, onDismiss = { details = null }) {
            MonoChip(value = node.path, label = stringResource(R.string.files_details_path))
            node.sizeBytes?.let {
                FactRow(stringResource(R.string.files_details_size), formatBytes(it))
            }
            node.modifiedAtEpochMillis?.let {
                FactRow(
                    stringResource(R.string.files_details_modified),
                    formatTimestamp(kotlin.time.Instant.fromEpochMilliseconds(it)),
                )
            }
        }
    }
}

@Composable
private fun folderName(pair: StoredPair, side: String): String {
    val endpoint = if (side == PairRunner.SOURCE_SIDE) pair.sourceConfig() else pair.targetConfig()
    return endpointPlace(endpoint)
}

@Composable
private fun Breadcrumbs(path: String, onOpen: (String) -> Unit) {
    val segments = path.split('/').filter { it.isNotEmpty() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.files_root),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.wattsync.muted,
            modifier = Modifier
                .clickable { onOpen("") }
                .defaultMinSize(minHeight = 48.dp)
                .padding(vertical = 12.dp),
        )
        var accumulated = ""
        segments.forEach { segment ->
            accumulated = if (accumulated.isEmpty()) segment else "$accumulated/$segment"
            Text(" / ", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.wattsync.muted)
            val target = accumulated
            Text(
                text = segment,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .clickable { onOpen(target) }
                    .defaultMinSize(minHeight = 48.dp)
                    .padding(vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun EntryList(
    entries: List<BrowserNode>,
    onOpenDirectory: (String) -> Unit,
    onShowDetails: (BrowserNode) -> Unit,
    emptyTitle: String,
    emptyBody: String,
) {
    if (entries.isEmpty()) {
        EmptyState(title = emptyTitle, body = emptyBody)
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
    ) {
        items(entries, key = { it.path }) { entry ->
            RowSurface(
                onClick = {
                    if (entry.isDirectory) onOpenDirectory(entry.path) else onShowDetails(entry)
                },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(
                            if (entry.isDirectory) R.drawable.ic_folder else R.drawable.ic_document,
                        ),
                        contentDescription = stringResource(
                            if (entry.isDirectory) R.string.cd_folder else R.string.cd_file,
                        ),
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.wattsync.muted,
                    )
                    Text(
                        text = entry.name,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 12.dp),
                    )
                }
                val meta = buildList {
                    if (!entry.isDirectory) entry.sizeBytes?.let { add(formatBytes(it)) }
                    entry.modifiedAtEpochMillis?.let {
                        add(formatTimestamp(kotlin.time.Instant.fromEpochMilliseconds(it)))
                    }
                }
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta.joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.wattsync.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
