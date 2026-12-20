package wattsync.app

import android.app.Application
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
 * It opens the backend once per session and closes it in [onCleared]; every listing goes through
 * [listChildren] so a folder shows its own children instead of its whole subtree, and a failed
 * listing surfaces as an error rather than as an empty folder.
 *
 * It never creates anything: a vault that does not exist is reported as such, not initialised,
 * because looking at a folder must not write a masterkey.
 */
class FileBrowserViewModel(application: Application) : AndroidViewModel(application) {

    private val services = AppServices.of(application)
    private val client = HttpClient(OkHttp) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 30_000
            socketTimeoutMillis = 120_000
            requestTimeoutMillis = 30 * 60_000
        }
    }

    val entries = mutableStateListOf<BrowserNode>()
    val searchResults = mutableStateListOf<FileEntry>()
    val currentPath = mutableStateOf("")
    val currentPairName = mutableStateOf<String?>(null)
    val currentSide = mutableStateOf<String?>(null)
    val isLoading = mutableStateOf(false)
    val errorMessage = mutableStateOf<String?>(null)
    val searchQuery = mutableStateOf("")

    private var backend: OpenedBackend? = null

    fun open(pair: StoredPair, side: String) {
        viewModelScope.launch(Dispatchers.IO) {
            closeBackend()
            isLoading.value = true
            errorMessage.value = null
            searchResults.clear()
            searchQuery.value = ""
            try {
                val endpoint = if (side == PairRunner.SOURCE_SIDE) pair.sourceConfig() else pair.targetConfig()
                val opened = BackendFactory(services, client)
                    .open(pair, endpoint, side, allowVaultCreation = false)
                backend = opened
                currentPairName.value = pair.name
                currentSide.value = side
                clearEntries()
                loadDirectory(opened.backend, "")
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Could not open $side"
            } finally {
                isLoading.value = false
            }
        }
    }

    fun openDirectory(path: String) {
        val current = backend ?: return
        viewModelScope.launch(Dispatchers.IO) {
            isLoading.value = true
            errorMessage.value = null
            try {
                loadDirectory(current.backend, path)
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Could not read $path"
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
        val current = backend
        if (query.isBlank() || current == null) {
            searchResults.clear()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            isLoading.value = true
            errorMessage.value = null
            try {
                val results = current.backend.search(query)
                searchResults.clear()
                searchResults.addAll(results)
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Search failed"
            } finally {
                isLoading.value = false
            }
        }
    }

    fun close() {
        viewModelScope.launch(Dispatchers.IO) { closeBackend() }
        clearEntries()
        searchResults.clear()
        searchQuery.value = ""
        currentPath.value = ""
        currentPairName.value = null
        currentSide.value = null
        errorMessage.value = null
    }

    fun clearSearch() {
        searchQuery.value = ""
        searchResults.clear()
    }

    override fun onCleared() {
        val opened = backend
        backend = null
        client.close()
        if (opened != null) runBlocking { opened.close() }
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
}
