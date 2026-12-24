package wattsync.app

import android.app.Application
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import wattsync.app.ui.UiText
import wattsync.app.ui.text
import wattsync.core.spi.Backend
import wattsync.core.spi.FileEntry
import wattsync.core.spi.listChildren
import wattsync.core.spi.search

data class BrowserNode(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long?,
    val modifiedAtEpochMillis: Long?,
)

/**
 * Read-only browsing of one side of a pair.
 *
 * It opens the backend once per session and closes it in [onCleared] — the app's HTTP client is shared and outlives the
 * screen, so only what browsing opened is closed here. Every listing goes through [listChildren] so a folder shows its
 * own children instead of its whole subtree, and a failed listing surfaces as an error rather than as an empty folder.
 *
 * It never creates anything: a vault that does not exist is reported as such, not initialised, because looking at a
 * folder must not write a masterkey.
 *
 * Two things it used to do badly are fixed here. A search used to fan out one backend request per keystroke with nothing
 * cancelling the previous one; now the request waits for a pause and replaces the one before it. And closing used to
 * block the main thread with `runBlocking` in [onCleared]; now the close is handed to [AppServices.ioScope].
 */
class FileBrowserViewModel(application: Application) : AndroidViewModel(application) {

    private val services = AppServices.of(application)

    val entries = mutableStateListOf<BrowserNode>()
    val searchResults = mutableStateListOf<FileEntry>()
    val currentPath = mutableStateOf("")
    val currentPairId = mutableStateOf<String?>(null)
    val currentPairName = mutableStateOf<String?>(null)
    val currentSide = mutableStateOf<String?>(null)
    val isLoading = mutableStateOf(false)
    val errorMessage = mutableStateOf<UiText?>(null)
    val searchQuery = mutableStateOf("")

    private var backend: OpenedBackend? = null
    private var searchJob: Job? = null
    private var loadJob: Job? = null

    fun open(pair: StoredPair, side: String) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            closeBackend()
            isLoading.value = true
            errorMessage.value = null
            searchResults.clear()
            searchQuery.value = ""
            try {
                val endpoint = if (side == PairRunner.SOURCE_SIDE) pair.sourceConfig() else pair.targetConfig()
                val opened = BackendFactory(services).open(pair, endpoint, side, allowVaultCreation = false)
                backend = opened
                currentPairId.value = pair.id
                currentPairName.value = pair.name
                currentSide.value = side
                clearEntries()
                loadDirectory(opened.backend, "")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorMessage.value = text(R.string.error_open_side, side, AppViewModel.describe(e))
            } finally {
                isLoading.value = false
            }
        }
    }

    fun switchSide(pair: StoredPair) {
        val other = if (currentSide.value == PairRunner.SOURCE_SIDE) {
            PairRunner.TARGET_SIDE
        } else {
            PairRunner.SOURCE_SIDE
        }
        open(pair, other)
    }

    fun openDirectory(path: String) {
        val current = backend ?: return
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            isLoading.value = true
            errorMessage.value = null
            try {
                loadDirectory(current.backend, path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorMessage.value = text(R.string.error_read_folder, path, AppViewModel.describe(e))
            } finally {
                isLoading.value = false
            }
        }
    }

    fun goUp() {
        val path = currentPath.value
        if (path.isEmpty()) return
        openDirectory(path.substringBeforeLast('/', ""))
    }

    fun search(query: String) {
        searchQuery.value = query
        searchJob?.cancel()
        if (query.isBlank()) {
            searchResults.clear()
            return
        }
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            delay(SEARCH_DEBOUNCE_MS)
            val current = backend ?: return@launch
            isLoading.value = true
            errorMessage.value = null
            try {
                val results = current.backend.search(query)
                searchResults.clear()
                searchResults.addAll(results)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorMessage.value = text(R.string.error_search, AppViewModel.describe(e))
            } finally {
                isLoading.value = false
            }
        }
    }

    fun close() {
        searchJob?.cancel()
        loadJob?.cancel()
        val opened = backend
        backend = null
        if (opened != null) services.ioScope.launch { runCatching { opened.close() } }
        clearEntries()
        searchResults.clear()
        searchQuery.value = ""
        currentPath.value = ""
        currentPairId.value = null
        currentPairName.value = null
        currentSide.value = null
        errorMessage.value = null
        isLoading.value = false
    }

    override fun onCleared() {
        searchJob?.cancel()
        loadJob?.cancel()
        val opened = backend
        backend = null
        if (opened != null) services.ioScope.launch { runCatching { opened.close() } }
        super.onCleared()
    }

    private suspend fun loadDirectory(target: Backend, path: String) {
        val children = target.listChildren(path)
        clearEntries()
        entries.addAll(
            children.map { entry ->
                BrowserNode(
                    path = entry.path,
                    name = entry.path.substringAfterLast('/'),
                    isDirectory = entry.isDirectory,
                    sizeBytes = entry.sizeBytes,
                    modifiedAtEpochMillis = entry.modifiedAtEpochMillis,
                )
            },
        )
        currentPath.value = path
    }

    private fun clearEntries() {
        entries.clear()
    }

    private suspend fun closeBackend() {
        val opened = backend
        backend = null
        opened?.close()
    }

    companion object {
        const val SEARCH_DEBOUNCE_MS = 300L
    }
}
