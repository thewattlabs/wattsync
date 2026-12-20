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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.core.log.TransferResult

@Composable
fun LogScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Transfer log",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { appViewModel.refreshLog() }) {
                Text("Refresh")
            }
        }
        if (appViewModel.logEntries.isEmpty()) {
            Text(
                "No transfers recorded yet.",
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
            return@Column
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(
                appViewModel.logEntries,
                key = { "${it.timestamp}-${it.direction}-${it.relativePath}-${it.result}" },
            ) { entry ->
                Column {
                    Text(entry.relativePath, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${entry.timestamp} ${entry.direction} ${entry.result}" +
                            if (entry.result != TransferResult.SUCCESS && entry.errorMessage != null) {
                                ": ${entry.errorMessage}"
                            } else {
                                ""
                            },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
