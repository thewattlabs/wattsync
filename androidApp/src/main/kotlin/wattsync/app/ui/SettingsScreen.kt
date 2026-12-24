package wattsync.app.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R

/**
 * Settings and the pages behind it (§4.1, §5).
 *
 * The three chips that swapped content underneath themselves became three rows and three screens: as chips, `Presets`,
 * `Debug log` and `About` read as three sub-apps rather than three places to go.
 */
enum class SettingsPage(@StringRes val label: Int) {
    LIST(R.string.nav_settings),
    PRESETS(R.string.settings_presets),
    DEBUG(R.string.settings_debug),
    ABOUT(R.string.settings_about),
}

@Composable
fun SettingsScreen(
    appViewModel: AppViewModel,
    page: SettingsPage,
    onOpenPage: (SettingsPage) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (page) {
        SettingsPage.LIST -> SettingsList(onOpenPage, modifier)
        SettingsPage.PRESETS -> PresetsScreen(appViewModel, modifier)
        SettingsPage.DEBUG -> DebugScreen(appViewModel, modifier)
        SettingsPage.ABOUT -> AboutScreen(modifier)
    }
}

@Composable
private fun SettingsList(onOpenPage: (SettingsPage) -> Unit, modifier: Modifier = Modifier) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        item {
            SettingsRow(SettingsPage.PRESETS, onOpenPage)
        }
        item {
            SettingsRow(SettingsPage.DEBUG, onOpenPage)
        }
        item {
            SettingsRow(SettingsPage.ABOUT, onOpenPage)
        }
        item {
            Text(
                text = stringResource(R.string.about_version, wattsync.app.BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.wattsync.muted,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        }
    }
}

@Composable
private fun SettingsRow(page: SettingsPage, onOpenPage: (SettingsPage) -> Unit) {
    RowSurface(
        onClick = { onOpenPage(page) },
        trailing = { Chevron() },
        modifier = Modifier.testTag("settings_${page.name.lowercase()}"),
    ) {
        Text(
            text = stringResource(page.label),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun Chevron() {
    Icon(
        painter = painterResource(R.drawable.ic_chevron_up),
        contentDescription = null,
        modifier = Modifier.size(16.dp).rotate(90f),
        tint = MaterialTheme.wattsync.muted,
    )
}
