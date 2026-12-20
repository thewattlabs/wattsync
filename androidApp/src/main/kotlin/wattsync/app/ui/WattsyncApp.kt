package wattsync.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import wattsync.app.AppViewModel

enum class AppScreen(val label: String, val glyph: String) {
    PAIRS("Pairs", "⇄"),
    FILES("Files", "▣"),
    DASHBOARD("Dashboard", "▤"),
    LOG("Log", "≡"),
    PRESETS("Presets", "★"),
    DEBUG("Debug", "⋯"),
}

@Composable
fun WattsyncApp(appViewModel: AppViewModel = viewModel()) {
    var screen by remember { mutableStateOf(AppScreen.PAIRS) }
    var showAddDialog by remember { mutableStateOf(false) }
    Scaffold(
        bottomBar = {
            NavigationBar {
                AppScreen.entries.forEach { item ->
                    NavigationBarItem(
                        selected = screen == item,
                        onClick = { screen = item },
                        icon = { Text(item.glyph, style = MaterialTheme.typography.titleMedium) },
                        label = { Text(item.label) },
                    )
                }
            }
        },
        floatingActionButton = {
            if (screen == AppScreen.PAIRS) {
                ExtendedFloatingActionButton(onClick = { showAddDialog = true }) {
                    Text("Add sync pair")
                }
            }
        },
    ) { contentPadding ->
        Column(Modifier.fillMaxSize().padding(contentPadding)) {
            AppStatusBar(appViewModel)
            when (screen) {
                AppScreen.PAIRS -> PairsScreen(appViewModel, Modifier.weight(1f))
                AppScreen.FILES -> FileBrowserScreen(appViewModel, Modifier.weight(1f))
                AppScreen.DASHBOARD -> DashboardScreen(appViewModel, Modifier.weight(1f))
                AppScreen.LOG -> LogScreen(appViewModel, Modifier.weight(1f))
                AppScreen.PRESETS -> PresetsScreen(appViewModel, Modifier.weight(1f))
                AppScreen.DEBUG -> DebugScreen(appViewModel, Modifier.weight(1f))
            }
        }
    }
    if (showAddDialog) {
        AddPairDialog(
            onDismiss = { showAddDialog = false },
            onAdd = {
                appViewModel.addPair(it)
                showAddDialog = false
            },
            presets = appViewModel.presets,
            onSavePreset = { endpoint, name -> appViewModel.savePreset(endpoint, name) },
        )
    }
}

@Composable
private fun AppStatusBar(appViewModel: AppViewModel) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("wattsync", style = MaterialTheme.typography.headlineMedium)
        appViewModel.lastSummary.value?.let { Text(it) }
        appViewModel.errorMessage.value?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        appViewModel.warningMessage.value?.let {
            Text(it, color = MaterialTheme.colorScheme.tertiary)
        }
    }
}
