package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.FileObserver
import androidx.core.content.ContextCompat
import dev.snapmaker.reloaded.jobs.WorkType
import java.nio.file.Files
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.nio.file.Path

@Immutable
data class RemovableSource(val label: String, val root: Path)
@Immutable
data class StorageBrowserState(
    val source: RemovableSource? = null,
    val directory: Path? = null,
    val entries: List<SourceEntry> = emptyList(),
    val busy: Boolean = false,
    val error: String? = null,
)

/** Browses the current mounted USB partition, never scans recursively. */
class StorageBrowserViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(StorageBrowserState())
    val state = mutableState.asStateFlow()

    private var observing = false
    private var observer: FileObserver? = null
    private var reloadPending = false
    private var rootReloadPending = false
    private val media = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { refresh() }
    }

    fun observe(resetRoot: Boolean = false) {
        if (observing) return
        observing = true
        // Artisan reports raw media_rw volumes through this privileged, data-less broadcast.
        // The machine APK already holds its required WRITE_MEDIA_STORAGE permission.
        val filter = IntentFilter("android.os.storage.action.VOLUME_STATE_CHANGED")
        ContextCompat.registerReceiver(getApplication(), media, filter, ContextCompat.RECEIVER_EXPORTED)
        if (resetRoot) load(null, null) else refresh()
    }

    fun stopObserving() {
        if (!observing) return
        observing = false
        observer?.stopWatching(); observer = null
        getApplication<Application>().unregisterReceiver(media)
    }

    fun refresh() = load(state.value.source, state.value.directory)
    fun enter(entry: SourceEntry) {
        if (entry.directory) load(state.value.source, entry.path)
    }
    fun up() {
        val current = state.value
        val source = current.source ?: return
        val directory = current.directory ?: return
        if (directory != source.root) load(source, directory.parent)
    }

    fun rename(entry: SourceEntry, name: String) = mutate { root ->
        SourceFiles.verify(root, entry)
        SourceFiles.rename(root, entry.path, name)
    }
    fun remove(entries: List<SourceEntry>, type: WorkType) = mutate { root -> SourceFiles.remove(root, entries, type) }

    private fun mutate(action: (Path) -> Unit) {
        val root = state.value.source?.root ?: return
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                kotlinx.coroutines.withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    check(StorageSources.discover(getApplication()).any { it.root == root }) {
                        getApplication<Application>().getString(dev.snapmaker.reloaded.touchscreen.R.string.storage_browser_no_drives)
                    }
                    action(root)
                }
            }
            catch (failure: Exception) { mutableState.update { it.copy(error = failure.message ?: "File operation failed") } }
            finally {
                mutableState.update { it.copy(busy = false) }
                if (state.value.error == null || reloadPending) refresh()
            }
        }
    }

    private fun load(source: RemovableSource?, directory: Path?) {
        if (state.value.busy) { reloadPending = true; if (source == null) rootReloadPending = true; return }
        mutableState.update { it.copy(source = source, directory = directory,
            entries = if (it.source == source && it.directory == directory) it.entries else emptyList(), busy = true, error = null) }
        viewModelScope.launch {
            try {
                val result = runInterruptible(Dispatchers.IO) {
                    val sources = StorageSources.discover(getApplication())
                    // Stock uses the current mounted USB partition directly, without a drive picker.
                    val mounted = sources.firstOrNull { it.root == source?.root } ?: sources.firstOrNull()
                    if (mounted == null) StorageBrowserState()
                    else {
                        val selected = directory?.takeIf { source?.root == mounted.root && Files.isDirectory(it) } ?: mounted.root
                        StorageBrowserState(mounted, selected, SourceFiles.list(mounted.root, selected))
                    }
                }
                mutableState.value = result
                observer?.stopWatching()
                observer = if (observing && result.directory != null) observeDirectory(result.directory) {
                    viewModelScope.launch { if (observing) refresh() }
                } else null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.update { it.copy(error = "Could not read removable storage: ${failure.message ?: failure.javaClass.simpleName}") }
            } finally {
                mutableState.update { it.copy(busy = false) }
                if (reloadPending && observing) {
                    reloadPending = false
                    val root = rootReloadPending
                    rootReloadPending = false
                    if (root) load(null, null) else refresh()
                }
            }
        }
    }

    override fun onCleared() {
        stopObserving()
    }
}
