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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R
import wattsync.app.formatTimestamp
import wattsync.core.log.DebugLevel

@Composable
fun DebugScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val shareTitle = stringResource(R.string.debug_share_title)
    var minLevel by remember { mutableStateOf(DebugLevel.DEBUG) }
    Column(modifier.fillMaxSize()) {
        SwitchRow(
            label = stringResource(R.string.debug_title),
            supporting = stringResource(R.string.debug_help),
            checked = appViewModel.debugLogEnabled.value,
            onCheckedChange = { appViewModel.setDebugLogEnabled(it) },
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        if (!appViewModel.debugLogEnabled.value) return@Column
        FieldLabel(
            text = stringResource(R.string.debug_level_title),
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        OptionGrid(
            options = DebugLevel.entries,
            selected = minLevel,
            onSelect = { level ->
                minLevel = level
                appViewModel.refreshDebugLog(level)
            },
            label = { level -> level.label() },
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            columns = 2,
        )
        Row(modifier = Modifier.padding(horizontal = 8.dp)) {
            TextButton(onClick = { appViewModel.refreshDebugLog(minLevel) }) {
                Text(stringResource(R.string.action_refresh))
            }
            TextButton(onClick = { appViewModel.clearDebugLog() }) {
                Text(stringResource(R.string.action_clear))
            }
            TextButton(
                onClick = {
                    val intent = appViewModel.exportDebugLog() ?: return@TextButton
                    context.startActivity(android.content.Intent.createChooser(intent, shareTitle))
                },
            ) { Text(stringResource(R.string.action_share)) }
        }
        if (appViewModel.debugLogEntries.isEmpty()) {
            EmptyState(
                title = stringResource(R.string.debug_empty_title),
                body = stringResource(R.string.debug_empty_body),
            )
            return@Column
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(
                appViewModel.debugLogEntries.size,
                key = { index ->
                    appViewModel.debugLogEntries[index].timestamp.toEpochMilliseconds().toString() + "-" + index
                },
            ) { index ->
                val entry = appViewModel.debugLogEntries[index]
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        text = "${formatTimestamp(entry.timestamp)} ${entry.level.label()} ${entry.tag}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.wattsync.muted,
                    )
                    Text(entry.message, style = MaterialTheme.typography.bodyMedium)
                    entry.throwable?.let { Text(it, style = MaterialTheme.typography.labelMedium) }
                }
            }
        }
    }
}
