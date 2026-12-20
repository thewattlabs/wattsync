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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.formatBytes
import wattsync.core.log.RunRecord
import wattsync.core.log.RunStatus

@Composable
fun DashboardScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatCard("Runs", appViewModel.totalRuns.value.toString(), Modifier.weight(1f))
            StatCard("Succeeded", appViewModel.successfulRuns.value.toString(), Modifier.weight(1f))
            StatCard("Failed", appViewModel.failedRuns.value.toString(), Modifier.weight(1f))
        }
        Text(
            "Transferred ${formatBytes(appViewModel.totalBytesTransferred.value)} in the last " +
                "${AppViewModel.DASHBOARD_RUN_LIMIT} runs at most",
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "Recent runs",
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
            style = MaterialTheme.typography.titleMedium,
        )
        if (appViewModel.runRecords.isEmpty()) {
            Text(
                "No runs recorded yet.",
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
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
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(record.syncPairName, style = MaterialTheme.typography.titleSmall)
                Text(
                    "${record.startedAt} · ${record.durationMillis / 1000} s · " +
                        "up ${record.uploadedFiles}, down ${record.downloadedFiles}, " +
                        "deleted ${record.deletedFiles}, failed ${record.failedFiles}",
                    style = MaterialTheme.typography.bodySmall,
                )
                record.errorMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
            Text(
                record.status.name,
                style = MaterialTheme.typography.labelMedium,
                color = when (record.status) {
                    RunStatus.SUCCESS -> MaterialTheme.colorScheme.primary
                    RunStatus.PARTIAL -> MaterialTheme.colorScheme.tertiary
                    RunStatus.FAILED -> MaterialTheme.colorScheme.error
                },
            )
        }
    }
}
