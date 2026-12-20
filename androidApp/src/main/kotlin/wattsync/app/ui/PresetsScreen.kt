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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.label
import wattsync.core.model.BackendPreset

@Composable
fun PresetsScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    if (appViewModel.presets.isEmpty()) {
        Text(
            "No saved presets. When you add a sync pair you can save its source or target " +
                "configuration here and reuse it for another pair.",
            modifier = modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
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
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(preset.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    "${preset.type.label()} ${preset.location}${preset.rootPath}".trim(),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(onClick = { appViewModel.removePreset(preset.id) }) {
                Text("Delete")
            }
        }
    }
}
