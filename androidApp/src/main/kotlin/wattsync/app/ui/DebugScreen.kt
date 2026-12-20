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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import android.content.Intent
import wattsync.app.AppViewModel
import wattsync.core.log.DebugLevel

@Composable
fun DebugScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var minLevel by remember { mutableStateOf(DebugLevel.DEBUG) }
    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Record a debug log", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Off by default. The log records file paths, server names and error messages, " +
                        "and stays on this device unless you share it.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = appViewModel.debugLogEnabled.value,
                onCheckedChange = { appViewModel.setDebugLogEnabled(it) },
            )
        }
        if (!appViewModel.debugLogEnabled.value) return@Column
        Row(modifier = Modifier.padding(horizontal = 16.dp)) {
            DebugLevel.entries.forEach { level ->
                FilterChip(
                    selected = minLevel == level,
                    onClick = {
                        minLevel = level
                        appViewModel.refreshDebugLog(level)
                    },
                    label = { Text(level.name) },
                )
            }
        }
        Row(modifier = Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { appViewModel.refreshDebugLog(minLevel) }) { Text("Refresh") }
            TextButton(onClick = { appViewModel.clearDebugLog() }) { Text("Clear") }
            TextButton(
                onClick = {
                    val intent = appViewModel.exportDebugLog() ?: return@TextButton
                    context.startActivity(Intent.createChooser(intent, "Share debug log"))
                },
            ) {
                Text("Share")
            }
        }
        if (appViewModel.debugLogEntries.isEmpty()) {
            Text(
                "Nothing recorded yet.",
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
            return@Column
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(
                appViewModel.debugLogEntries,
                key = { "${it.timestamp}-${it.tag}-${it.message}" },
            ) { entry ->
                Column {
                    Text(
                        "${entry.timestamp} ${entry.level} ${entry.tag}",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Text(entry.message, style = MaterialTheme.typography.bodySmall)
                    entry.throwable?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}
