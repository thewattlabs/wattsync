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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R
import wattsync.app.folderDisplayName
import wattsync.core.model.BackendPreset
import wattsync.core.model.BackendType

@Composable
fun PresetsScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    if (appViewModel.presets.isEmpty()) {
        Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.presets_empty_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.presets_empty_body), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(appViewModel.presets, key = { it.id }) { preset ->
            PresetCard(preset, appViewModel)
        }
    }
}

@Composable
private fun PresetCard(preset: BackendPreset, appViewModel: AppViewModel) {
    val context = LocalContext.current
    var confirm by remember(preset.id) { mutableStateOf(false) }
    val location = if (preset.type == BackendType.LOCAL) {
        folderDisplayName(context, preset.location)
    } else {
        preset.location
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(preset.name, style = MaterialTheme.typography.titleSmall)
                Text("${preset.type.label()} $location${preset.rootPath}", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { confirm = true }) {
                Text(stringResource(R.string.action_delete))
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.presets_delete_title)) },
            text = { Text(stringResource(R.string.presets_delete_body, preset.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        appViewModel.removePreset(preset.id)
                        confirm = false
                    },
                ) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}
