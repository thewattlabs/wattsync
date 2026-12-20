package wattsync.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel

private enum class SettingsSection(val label: String) {
    PRESETS("Presets"),
    DEBUG("Debug"),
}

/**
 * The two screens that are configuration rather than syncing. They live behind one entry because a
 * bottom bar with six items is one too many: five is the maximum that stays legible and tappable.
 */
@Composable
fun SettingsScreen(appViewModel: AppViewModel, modifier: Modifier = Modifier) {
    var section by remember { mutableStateOf(SettingsSection.PRESETS) }
    Column(modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            SettingsSection.entries.forEach { item ->
                FilterChip(
                    selected = section == item,
                    onClick = { section = item },
                    label = { Text(item.label) },
                )
                Spacer(Modifier.width(8.dp))
            }
        }
        when (section) {
            SettingsSection.PRESETS -> PresetsScreen(appViewModel, Modifier.weight(1f))
            SettingsSection.DEBUG -> DebugScreen(appViewModel, Modifier.weight(1f))
        }
    }
}
