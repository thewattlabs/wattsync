package wattsync.app.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import wattsync.app.AppViewModel
import wattsync.app.NotificationRoute
import wattsync.app.R

enum class Screen(
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
    @StringRes val description: Int,
) {
    PAIRS(R.string.nav_pairs, R.drawable.ic_pairs, R.string.cd_nav_pairs),
    FILES(R.string.nav_files, R.drawable.ic_files, R.string.cd_nav_files),
    ACTIVITY(R.string.nav_dashboard, R.drawable.ic_dashboard, R.string.cd_nav_dashboard),
    LOG(R.string.nav_log, R.drawable.ic_log, R.string.cd_nav_log),
    SETTINGS(R.string.nav_settings, R.drawable.ic_settings, R.string.cd_nav_settings),
}

/**
 * The app shell: one tab bar, one snackbar, and one place that knows which screen is showing.
 *
 * Screen state is `rememberSaveable`, so a rotation keeps the tab and the editor open instead of dropping the user back
 * on the first screen with a half-filled form dismissed. The snackbar is the app's only channel for results and
 * failures — the status line that used to sit above every screen is gone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WattsyncApp(appViewModel: AppViewModel = viewModel()) {
    var screen by rememberSaveable { mutableStateOf(Screen.PAIRS) }
    var editorOpen by rememberSaveable { mutableStateOf(false) }
    var editingPairId by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    LaunchedEffect(NotificationRoute.pairId.value) {
        if (NotificationRoute.pairId.value != null) {
            screen = Screen.PAIRS
            NotificationRoute.pairId.value = null
        }
    }

    LaunchedEffect(Unit) {
        appViewModel.messages.collect { message ->
            val result = snackbarHostState.showSnackbar(
                message = message.text.resolve(context),
                actionLabel = message.actionLabel?.resolve(context),
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) {
                when (message.action) {
                    UiAction.OPEN_LOG -> screen = Screen.LOG
                    UiAction.OPEN_DEBUG_LOG -> screen = Screen.SETTINGS
                    UiAction.OPEN_PAIRS -> screen = Screen.PAIRS
                    null -> Unit
                }
            }
        }
    }

    BackHandler(enabled = editorOpen) {
        appViewModel.endEditing()
        editorOpen = false
        editingPairId = null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val titleRes = when {
                        editorOpen && editingPairId == null -> R.string.editor_title_create
                        editorOpen -> R.string.editor_title_edit
                        else -> screen.label
                    }
                    Text(stringResource(titleRes))
                },
            )
        },
        bottomBar = {
            if (!editorOpen) {
                NavigationBar {
                    Screen.entries.forEach { item ->
                        NavigationBarItem(
                            selected = screen == item,
                            onClick = { screen = item },
                            icon = {
                                Icon(
                                    painter = painterResource(item.icon),
                                    contentDescription = stringResource(item.description),
                                )
                            },
                            label = { Text(stringResource(item.label)) },
                            modifier = Modifier.testTag(
                                when (item) {
                                    Screen.PAIRS -> "nav_pairs"
                                    Screen.FILES -> "nav_files"
                                    Screen.ACTIVITY -> "nav_activity"
                                    Screen.LOG -> "nav_log"
                                    Screen.SETTINGS -> "nav_settings"
                                },
                            ),
                        )
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (!editorOpen && screen == Screen.PAIRS) {
                ExtendedFloatingActionButton(
                    modifier = Modifier.testTag("add_pair"),
                    onClick = {
                        appViewModel.beginEditing(null)
                        editingPairId = null
                        editorOpen = true
                    },
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_add),
                        contentDescription = null,
                    )
                    Text(
                        text = stringResource(R.string.action_create_pair),
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        },
    ) { contentPadding ->
        Box(Modifier.fillMaxSize().padding(contentPadding)) {
            if (editorOpen) {
                PairEditorScreen(
                    appViewModel = appViewModel,
                    onDone = {
                        appViewModel.endEditing()
                        editorOpen = false
                        editingPairId = null
                    },
                )
            } else {
                when (screen) {
                    Screen.PAIRS -> PairsScreen(
                        appViewModel = appViewModel,
                        onCreate = {
                            appViewModel.beginEditing(null)
                            editingPairId = null
                            editorOpen = true
                        },
                        onEdit = { pair ->
                            appViewModel.beginEditing(pair)
                            editingPairId = pair.id
                            editorOpen = true
                        },
                    )
                    Screen.FILES -> FileBrowserScreen(appViewModel)
                    Screen.ACTIVITY -> DashboardScreen(appViewModel)
                    Screen.LOG -> LogScreen(appViewModel)
                    Screen.SETTINGS -> SettingsScreen(appViewModel)
                }
            }
        }
    }
}
