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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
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
    var minLevel by remember { mutableStateOf(DebugLevel.DEBUG) }
    Column(modifier.fillMaxSize()) {
        SwitchRow(
            label = stringResource(R.string.debug_title),
            supporting = stringResource(R.string.debug_help),
            checked = appViewModel.debugLogEnabled.value,
            onCheckedChange = { appViewModel.setDebugLogEnabled(it) },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        if (!appViewModel.debugLogEnabled.value) return@Column
        Text(
            text = stringResource(R.string.debug_level_title),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Row(
            modifier = Modifier.padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DebugLevel.entries.forEach { level ->
                FilterChip(
                    selected = minLevel == level,
                    onClick = {
                        minLevel = level
                        appViewModel.refreshDebugLog(level)
                    },
                    label = { Text(level.label()) },
                )
            }
        }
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
                    context.startActivity(
                        android.content.Intent.createChooser(
                            intent,
                            context.getString(R.string.debug_share_title),
                        ),
                    )
                },
            ) { Text(stringResource(R.string.action_share)) }
        }
        if (appViewModel.debugLogEntries.isEmpty()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.debug_empty_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.debug_empty_body), style = MaterialTheme.typography.bodyMedium)
            }
            return@Column
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(
                appViewModel.debugLogEntries.size,
                key = { index -> appViewModel.debugLogEntries[index].timestamp.toEpochMilliseconds().toString() + "-" + index },
            ) { index ->
                val entry = appViewModel.debugLogEntries[index]
                Column {
                    Text(
                        "${formatTimestamp(entry.timestamp)} ${entry.level.label()} ${entry.tag}",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Text(entry.message, style = MaterialTheme.typography.bodySmall)
                    entry.throwable?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

@Composable
fun AboutScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val notices = remember {
        runCatching {
            context.assets.open("NOTICE").bufferedReader().use { it.readText() }
        }.getOrNull()
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.about_version, wattsync.app.BuildConfig.VERSION_NAME),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(stringResource(R.string.about_licence_title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.about_licence_body), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.about_notices_title), style = MaterialTheme.typography.titleSmall)
        Text(
            text = notices ?: stringResource(R.string.about_notices_missing),
            style = MaterialTheme.typography.bodySmall,
            color = if (notices == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        Text(stringResource(R.string.about_trademarks), style = MaterialTheme.typography.bodySmall)
    }
}
