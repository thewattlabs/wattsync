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
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R
import wattsync.app.formatBytes
import wattsync.app.formatDuration
import wattsync.core.log.TransferLogEntry

@Composable
fun LogScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    var pairFilter by rememberSaveable { mutableStateOf<String?>(null) }
    val entries = appViewModel.logEntriesFor(pairFilter)

    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = pairFilter == null,
                onClick = { pairFilter = null },
                label = { Text(stringResource(R.string.log_filter_all)) },
            )
            appViewModel.pairs.take(3).forEach { pair ->
                FilterChip(
                    selected = pairFilter == pair.id,
                    onClick = { pairFilter = pair.id },
                    label = { Text(pair.name) },
                )
            }
        }
        if (entries.isEmpty()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.log_empty_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.log_empty_body), style = MaterialTheme.typography.bodyMedium)
            }
            return@Column
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(entries, key = { it.id }) { entry ->
                TransferRow(entry, appViewModel.pairs.firstOrNull { it.id == entry.syncPairId }?.name)
            }
        }
    }
}

@Composable
private fun TransferRow(entry: TransferLogEntry, pairName: String?) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(entry.relativePath, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = stringResource(
                    R.string.log_entry_meta,
                    relativeTime(entry.timestamp),
                    entry.direction.label(),
                    formatBytes(entry.sizeBytes),
                    formatDuration(entry.durationMillis),
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = "${entry.result.label()}${pairName?.let { " · $it" }.orEmpty()}",
                style = MaterialTheme.typography.bodySmall,
                color = if (entry.result == wattsync.core.log.TransferResult.SUCCESS) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
            entry.errorMessage?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            entry.plaintextSha256?.let {
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                Text(
                    stringResource(R.string.log_digest_plaintext, it),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            entry.ciphertextSha256?.let {
                Text(
                    stringResource(R.string.log_digest_ciphertext, it),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}
