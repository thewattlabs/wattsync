package wattsync.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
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

private enum class SettingsSection(val label: Int) {
    PRESETS(R.string.settings_presets),
    DEBUG(R.string.settings_debug),
    ABOUT(R.string.settings_about),
}

@Composable
fun SettingsScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    var section by rememberSaveable { mutableStateOf(SettingsSection.PRESETS) }
    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsSection.entries.forEach { item ->
                FilterChip(
                    selected = section == item,
                    onClick = { section = item },
                    label = { Text(stringResource(item.label)) },
                )
            }
        }
        when (section) {
            SettingsSection.PRESETS -> PresetsScreen(appViewModel, Modifier.weight(1f))
            SettingsSection.DEBUG -> DebugScreen(appViewModel, Modifier.weight(1f))
            SettingsSection.ABOUT -> AboutScreen(Modifier.weight(1f))
        }
    }
}
