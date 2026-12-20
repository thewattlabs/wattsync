package wattsync.app.ui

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
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import wattsync.app.AppViewModel
import wattsync.app.FileBrowserViewModel
import wattsync.app.PairRunner
import wattsync.app.formatBytes

@Composable
fun FileBrowserScreen(
    appViewModel: AppViewModel,
    modifier: Modifier = Modifier,
    browser: FileBrowserViewModel = viewModel(),
) {
    Column(modifier.fillMaxSize()) {
        val side = browser.currentSide.value
        if (side == null) {
            PairPicker(appViewModel, browser)
            return@Column
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${browser.currentPairName.value.orEmpty()} · $side",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    if (browser.currentPath.value.isEmpty()) "/" else "/${browser.currentPath.value}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(
                onClick = { browser.goUp() },
                enabled = browser.currentPath.value.isNotEmpty(),
            ) {
                Text("Up")
            }
            TextButton(onClick = { browser.close() }) {
                Text("Close")
            }
        }
        OutlinedTextField(
            value = browser.searchQuery.value,
            onValueChange = { browser.search(it) },
            label = { Text("Search this side") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        browser.errorMessage.value?.let {
            Text(
                it,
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
                    BrowserRow(it.path.substringAfterLast('/'), it.path, it.isDirectory, it.sizeBytes)
                },
                onOpen = { path -> browser.openDirectory(path) },
                emptyText = "No match for \"${browser.searchQuery.value}\".",
            )
            return@Column
        }
        EntryList(
            entries = browser.entries.map {
                BrowserRow(it.name, it.path, it.isDirectory, it.sizeBytes)
            },
            onOpen = { path -> browser.openDirectory(path) },
            emptyText = "This folder is empty.",
        )
    }
}

private data class BrowserRow(
    val label: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long?,
)

@Composable
private fun PairPicker(appViewModel: AppViewModel, browser: FileBrowserViewModel) {
    if (appViewModel.pairs.isEmpty()) {
        Text(
            "No sync pairs yet. Add one to browse its folders.",
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
        return
    }
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text("Browse a pair's folders", style = MaterialTheme.typography.titleMedium)
        }
        items(appViewModel.pairs, key = { it.id }) { pair ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(pair.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { browser.open(pair, PairRunner.SOURCE_SIDE) }) {
                        Text("Source")
                    }
                    TextButton(onClick = { browser.open(pair, PairRunner.TARGET_SIDE) }) {
                        Text("Target")
                    }
                }
            }
        }
    }
}

@Composable
private fun EntryList(
    entries: List<BrowserRow>,
    onOpen: (String) -> Unit,
    emptyText: String,
) {
    if (entries.isEmpty()) {
        Text(
            emptyText,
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
                    .clickable(enabled = entry.isDirectory) { onOpen(entry.path) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (entry.isDirectory) "▶ ${entry.label}" else entry.label,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                if (!entry.isDirectory) {
                    Text(
                        formatBytes(entry.sizeBytes ?: 0),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
