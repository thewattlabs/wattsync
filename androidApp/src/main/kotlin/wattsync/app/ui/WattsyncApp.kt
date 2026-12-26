package wattsync.app.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.lifecycle.viewmodel.compose.viewModel
import wattsync.app.AppViewModel
import wattsync.app.NotificationRoute
import wattsync.app.PairRunner
import wattsync.app.RunCredentials
import wattsync.app.R

/**
 * The three destinations of `DESIGN.md` §4.1.
 *
 * `Log` and `Activity` were two views of the same history and `Files` is one pair's contents rather than a peer of the
 * pairs, so both folded away: Activity holds runs and file history as two segments, and files is reached from the pair
 * it belongs to.
 */
enum class Destination(
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
    @StringRes val description: Int,
) {
    SYNC(R.string.nav_sync, R.drawable.ic_pairs, R.string.cd_nav_sync),
    ACTIVITY(R.string.nav_dashboard, R.drawable.ic_dashboard, R.string.cd_nav_dashboard),
    SETTINGS(R.string.nav_settings, R.drawable.ic_settings, R.string.cd_nav_settings),
}

/**
 * The app shell: one top bar, one tab bar, one snackbar, and one place that knows which screen is showing.
 *
 * Everything that can be pushed — a pair's detail, its files, the editor, a Settings subpage — is a full-screen push
 * with a back arrow, and all of it is `rememberSaveable`, so a rotation keeps the destination and the open detail
 * instead of dropping the user back on the first screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WattsyncApp(appViewModel: AppViewModel = viewModel()) {
    var destination by rememberSaveable { mutableStateOf(Destination.SYNC) }
    var openPairId by rememberSaveable { mutableStateOf<String?>(null) }
    var filesPairId by rememberSaveable { mutableStateOf<String?>(null) }
    var filesSide by rememberSaveable { mutableStateOf(PairRunner.SOURCE_SIDE) }
    var editorOpen by rememberSaveable { mutableStateOf(false) }
    var editingPairId by rememberSaveable { mutableStateOf<String?>(null) }
    var settingsPage by rememberSaveable { mutableStateOf(SettingsPage.LIST) }
    var activitySegment by rememberSaveable { mutableStateOf(ActivitySegment.RUNS) }
    var activityFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var verifyingPairId by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    val openPair = openPairId?.let { id -> appViewModel.pairs.firstOrNull { it.id == id } }
    val filesPair = filesPairId?.let { id -> appViewModel.pairs.firstOrNull { it.id == id } }
    val pushed = editorOpen || filesPair != null || openPair != null || settingsPage != SettingsPage.LIST

    fun popOneLevel() {
        when {
            editorOpen -> {
                appViewModel.endEditing()
                editorOpen = false
                editingPairId = null
            }
            filesPair != null -> filesPairId = null
            openPair != null -> openPairId = null
            settingsPage != SettingsPage.LIST -> settingsPage = SettingsPage.LIST
        }
    }

    LaunchedEffect(NotificationRoute.pairId.value) {
        val pairId = NotificationRoute.pairId.value
        if (pairId != null) {
            destination = Destination.SYNC
            settingsPage = SettingsPage.LIST
            filesPairId = null
            openPairId = pairId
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
                    UiAction.OPEN_LOG -> {
                        destination = Destination.ACTIVITY
                        activitySegment = ActivitySegment.FILES
                        openPairId = null
                        filesPairId = null
                        editorOpen = false
                        settingsPage = SettingsPage.LIST
                    }
                    UiAction.OPEN_DEBUG_LOG -> {
                        destination = Destination.SETTINGS
                        settingsPage = SettingsPage.DEBUG
                        openPairId = null
                        filesPairId = null
                        editorOpen = false
                    }
                    UiAction.OPEN_PAIRS -> {
                        destination = Destination.SYNC
                        settingsPage = SettingsPage.LIST
                    }
                    null -> Unit
                }
            }
        }
    }

    BackHandler(enabled = pushed) { popOneLevel() }

    val title = when {
        editorOpen && editingPairId == null -> stringResource(R.string.editor_title_create)
        editorOpen -> stringResource(R.string.editor_title_edit)
        filesPair != null -> filesPair.name
        openPair != null -> openPair.name
        settingsPage != SettingsPage.LIST -> stringResource(settingsPage.label)
        else -> stringResource(destination.label)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = title, style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    if (pushed) {
                        IconButton(onClick = { popOneLevel() }, modifier = Modifier.testTag("back")) {
                            Icon(
                                painter = painterResource(R.drawable.ic_back),
                                contentDescription = stringResource(R.string.cd_back),
                            )
                        }
                    }
                },
                actions = {
                    when {
                        editorOpen -> Unit
                        filesPair != null -> Unit
                        openPair != null -> PairOverflowAction(
                            onVerify = { verifyingPairId = openPair.id },
                            appViewModel = appViewModel,
                            pair = openPair,
                            onEdit = {
                                appViewModel.beginEditing(openPair)
                                editingPairId = openPair.id
                                editorOpen = true
                            },
                            onBrowseFiles = {
                                filesSide = PairRunner.SOURCE_SIDE
                                filesPairId = openPair.id
                            },
                            onRemoved = { openPairId = null },
                        )
                        destination == Destination.SYNC -> IconButton(
                            onClick = {
                                appViewModel.beginEditing(null)
                                editingPairId = null
                                editorOpen = true
                            },
                            modifier = Modifier.testTag("add_pair"),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_add),
                                contentDescription = stringResource(R.string.cd_add),
                            )
                        }
                        destination == Destination.ACTIVITY -> ActivityFilterAction(
                            appViewModel = appViewModel,
                            selected = activityFilter,
                            onSelect = { activityFilter = it },
                        )
                        else -> Unit
                    }
                },
            )
        },
        bottomBar = {
            if (!pushed) {
                NavigationBar {
                    Destination.entries.forEach { item ->
                        NavigationBarItem(
                            selected = destination == item,
                            onClick = { destination = item },
                            icon = {
                                Icon(
                                    painter = painterResource(item.icon),
                                    contentDescription = stringResource(item.description),
                                )
                            },
                            label = { Text(stringResource(item.label)) },
                            modifier = Modifier.testTag(item.testTag()),
                        )
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { contentPadding ->
        Box(Modifier.fillMaxSize().padding(contentPadding)) {
            when {
                editorOpen -> PairEditorScreen(
                    appViewModel = appViewModel,
                    onDone = {
                        appViewModel.endEditing()
                        editorOpen = false
                        editingPairId = null
                    },
                )
                filesPair != null -> FileBrowserScreen(
                    appViewModel = appViewModel,
                    pair = filesPair,
                    initialSide = filesSide,
                    onClose = { filesPairId = null },
                )
                openPair != null -> PairDetailScreen(
                    appViewModel = appViewModel,
                    pair = openPair,
                    onBrowseFiles = {
                        filesSide = PairRunner.SOURCE_SIDE
                        filesPairId = openPair.id
                    },
                    onEdit = {
                        appViewModel.beginEditing(openPair)
                        editingPairId = openPair.id
                        editorOpen = true
                    },
                )
                destination == Destination.SYNC -> PairsScreen(
                    appViewModel = appViewModel,
                    onOpenPair = { pair -> openPairId = pair.id },
                    onCreate = {
                        appViewModel.beginEditing(null)
                        editingPairId = null
                        editorOpen = true
                    },
                )
                destination == Destination.ACTIVITY -> ActivityScreen(
                    appViewModel = appViewModel,
                    segment = activitySegment,
                    onSegmentChange = { activitySegment = it },
                    pairFilter = activityFilter,
                )
                else -> SettingsScreen(
                    appViewModel = appViewModel,
                    page = settingsPage,
                    onOpenPage = { settingsPage = it },
                )
            }
        }
    }

    val verifyingPair = verifyingPairId?.let { id -> appViewModel.pairs.firstOrNull { it.id == id } }
    if (verifyingPair != null) {
        VerifySheet(
            appViewModel = appViewModel,
            pair = verifyingPair,
            credentials = RunCredentials(),
            credentialsEntered = false,
            onDismiss = { verifyingPairId = null },
        )
    }
}

private fun Destination.testTag(): String = when (this) {
    Destination.SYNC -> "nav_sync"
    Destination.ACTIVITY -> "nav_activity"
    Destination.SETTINGS -> "nav_settings"
}
