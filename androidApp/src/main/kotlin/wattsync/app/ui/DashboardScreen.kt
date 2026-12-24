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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R
import wattsync.app.formatBytes
import wattsync.app.formatDuration
import wattsync.app.formatTimestamp
import wattsync.core.log.RunRecord
import wattsync.core.log.RunStatus

@Composable
fun DashboardScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatCard(stringResource(R.string.dash_runs), appViewModel.totalRuns.value.toString(), Modifier.weight(1f))
            StatCard(
                stringResource(R.string.dash_succeeded),
                appViewModel.successfulRuns.value.toString(),
                Modifier.weight(1f),
            )
            StatCard(stringResource(R.string.dash_failed), appViewModel.failedRuns.value.toString(), Modifier.weight(1f))
        }
        Text(
            text = stringResource(
                R.string.dash_caption,
                AppViewModel.DASHBOARD_RUN_LIMIT,
                formatBytes(appViewModel.totalBytesTransferred.value),
            ),
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text = stringResource(R.string.dash_recent),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
            style = MaterialTheme.typography.titleMedium,
        )
        if (appViewModel.runRecords.isEmpty()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.dash_empty_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.dash_empty_body), style = MaterialTheme.typography.bodyMedium)
            }
            return@Column
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(appViewModel.runRecords, key = { it.id }) { record ->
                RunRow(record)
            }
        }
    }
}

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier = modifier) {
        Column(Modifier.padding(12.dp)) {
            Text(value, style = MaterialTheme.typography.headlineSmall)
            Text(label, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RunRow(record: RunRecord) {
    var expanded by remember(record.id) { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(record.syncPairName, style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "${relativeTime(record.startedAt)} · ${formatDuration(record.durationMillis)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    text = record.status.label(),
                    style = MaterialTheme.typography.labelMedium,
                    color = when (record.status) {
                        RunStatus.SUCCESS -> MaterialTheme.colorScheme.primary
                        RunStatus.PARTIAL -> MaterialTheme.colorScheme.tertiary
                        RunStatus.FAILED -> MaterialTheme.colorScheme.error
                    },
                )
            }
            Text(
                text = stringResource(
                    R.string.dash_run_counts,
                    record.uploadedFiles + record.downloadedFiles,
                    record.skippedFiles,
                    record.deletedFiles,
                    record.failedFiles,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            if (record.conflictFiles > 0) {
                Text(
                    text = stringResource(R.string.dash_run_conflicts, record.conflictFiles),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            record.errorMessage?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (expanded) {
                Text(
                    text = stringResource(
                        R.string.dash_run_bytes,
                        formatBytes(record.downloadedBytes),
                        formatBytes(record.uploadedBytes),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "${formatTimestamp(record.startedAt)} → ${formatTimestamp(record.finishedAt)}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = stringResource(R.string.dash_run_scanned, record.scannedFiles),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
