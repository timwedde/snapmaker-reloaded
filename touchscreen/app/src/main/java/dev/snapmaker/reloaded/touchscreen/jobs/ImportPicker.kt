package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Application
import android.os.Build
import android.util.LruCache
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.stockClick
import androidx.activity.compose.BackHandler
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.rememberStoragePermission
import kotlinx.coroutines.ensureActive

@Composable
fun ImportPicker(library: JobLibraryViewModel, back: () -> Unit, dismiss: () -> Unit) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val factory = remember(application) { ViewModelProvider.AndroidViewModelFactory(application) }
    val browser: StorageBrowserViewModel = viewModel(factory = factory)
    val state by browser.state.collectAsStateWithLifecycle()
    val libraryState by library.state.collectAsStateWithLifecycle()
    val type = LocalWorkType.current
    var preview by remember(type) { mutableStateOf<SourceEntry?>(null) }
    var renaming by remember(type) { mutableStateOf<SourceEntry?>(null) }
    var removal by remember(type) { mutableStateOf<List<SourceEntry>?>(null) }
    var selecting by remember(type) { mutableStateOf(false) }
    var checked by remember(type) { mutableStateOf(setOf<java.nio.file.Path>()) }
    fun clearSelection() { selecting = false; checked = emptySet() }
    LaunchedEffect(state.directory) { preview = null; removal = null; renaming = null; clearSelection() }
    LaunchedEffect(state.entries) {
        preview = preview?.takeIf { it in state.entries }
        removal = removal?.takeIf { state.entries.containsAll(it) }
        renaming = renaming?.takeIf { it in state.entries }
        checked = checked.intersect(state.entries.map { it.path }.toSet())
        if (state.entries.isEmpty()) clearSelection()
    }
    val order = library.order
    val entries = remember(state.entries, order, type) {
        state.entries.filter { it.visibleFor(type) }.sortedWith(order.comparator({ entry -> entry.path.fileName.toString() }, SourceEntry::modified))
    }
    val chosen = remember(entries, checked) { entries.filter { it.path in checked } }
    val enabled = !state.busy && !libraryState.busy
    val (granted, requestPermission) = rememberStoragePermission(StorageSources.requiresPermission, context.applicationContext)
    val supported = Build.VERSION.SDK_INT == Build.VERSION_CODES.Q
    var opened by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(granted, supported) {
        if (granted || !supported) { browser.observe(resetRoot = !opened); opened = true }
        onDispose { browser.stopObserving() }
    }

    LaunchedEffect(state.source, state.busy, granted) {
        val current = browser.state.value
        if (granted && !current.busy && current.error == null && current.source == null) dismiss()
    }
    val nested = state.source != null && state.directory != state.source?.root
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BackHandler { if (selecting) clearSelection() else if (nested && !state.busy) browser.up() else back() }
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                StockPageHeader(stringResource(R.string.stock_files), back, height = 104.dp, titleWeight = FontWeight.Normal)
                Column(Modifier.fillMaxSize().padding(horizontal = 48.dp)) {
                    FileBrowserToolbar(usb = true, showUsb = true, selectLocal = dismiss, selectUsb = {},
                        enabled = !state.busy && !libraryState.busy, up = if (nested) browser::up else null) {
                        val renameTarget = chosen.singleOrNull()?.takeUnless { it.directory }
                        FileBrowserSelectionActions(
                            selecting = selecting,
                            enabled = enabled,
                            hasEntries = entries.isNotEmpty(),
                            canSelectAll = chosen.isNotEmpty() && chosen.size < entries.size,
                            canRename = renameTarget != null,
                            order = order,
                            onSelectAll = { checked = entries.map { it.path }.toSet() },
                            onRename = { renameTarget?.let { renaming = it } },
                            onOrder = { library.order = it },
                            onToggleSelecting = { if (selecting) clearSelection() else selecting = true },
                        )
                    }
                    Spacer(Modifier.height(32.dp))
                    if (!granted && supported) {
                        Text(stringResource(R.string.storage_browser_permission_help))
                        Button(onClick = stockClick(requestPermission)) {
                            Text(stringResource(R.string.storage_browser_allow))
                        }
                    } else {
                        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (!state.busy && state.error == null && entries.isEmpty()) {
                            EmptyFileList(state.source == null)
                        } else FileGrid(selecting, actions = {
                            FileActionBar(toUsb = false, enabled = enabled && chosen.isNotEmpty(),
                                canCopy = state.directory != null && state.source != null, copy = {
                                    library.copyToLocal(requireNotNull(state.source).root, requireNotNull(state.directory), chosen, type)
                                    clearSelection()
                                }, delete = { removal = chosen }, cancel = ::clearSelection)
                        }) {
                            items(entries, key = { it.path.toString() }) { entry ->
                                BrowserCard(entry.path.fileName.toString(), rememberFileDescription(entry.size.takeUnless { entry.directory }, entry.modified),
                                    enabled, selecting, entry.path in checked, onClick = {
                                        if (selecting) checked = if (entry.path in checked) checked.minusElement(entry.path) else checked.plusElement(entry.path)
                                        else if (entry.directory) browser.enter(entry)
                                        else preview = entry
                                    }) {
                                    if (entry.directory) Image(painterResource(R.drawable.stock_folder), null, Modifier.size(154.dp))
                                    else state.source?.let { SourceThumbnail(it.root, entry) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    FileCopyStatus(library, toUsb = false)
    preview?.let { entry ->
        val root = state.source?.root
        if (root != null) SourcePreview(root, entry, !state.busy && !libraryState.busy,
            dismiss = { preview = null },
            import = { mode -> preview = null; library.importForPrint(root, entry.path, mode); dismiss() })
    }
    renaming?.let { entry ->
        dev.snapmaker.reloaded.touchscreen.settings.TextKeyboard(stringResource(R.string.file_rename), entry.path.fileName.toString(),
            stringResource(R.string.file_name_help), { SourceFiles.validName(it) && WorkType.fromFileName(it) == type }, { renaming = null }, { name ->
                renaming = null; preview = null; browser.rename(entry, name)
            })
    }
    removal?.let { entriesToRemove ->
        dev.snapmaker.reloaded.touchscreen.StockAlertDialog(onDismissRequest = { removal = null },
            title = { Text(stringResource(R.string.stock_delete)) },
            text = { Text(if (entriesToRemove.any { it.directory }) stringResource(R.string.files_delete_folder)
                else if (entriesToRemove.size == 1) stringResource(R.string.file_usb_delete_help, entriesToRemove.single().path.fileName.toString())
                else stringResource(R.string.file_delete_many_help, entriesToRemove.size)) },
            confirmButton = { TextButton(stockClick({ removal = null; preview = null; clearSelection(); browser.remove(entriesToRemove, type) }), enabled = !state.busy) { Text(stringResource(R.string.stock_delete)) } },
            dismissButton = { TextButton(stockClick({ removal = null })) { Text(stringResource(R.string.cancel)) } })
    }
}

private data class SourceMetadataKey(val root: String, val path: String, val size: Long, val modified: Long)
private val sourceMetadataCache = LruCache<SourceMetadataKey, dev.snapmaker.reloaded.jobs.JobMetadata>(64)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private val usbScanDispatcher = Dispatchers.IO.limitedParallelism(2)

private suspend fun cachedSourceMetadata(
    root: java.nio.file.Path,
    entry: SourceEntry,
    checkActive: () -> Unit,
): dev.snapmaker.reloaded.jobs.JobMetadata {
    val key = SourceMetadataKey(root.toString(), entry.path.toString(), entry.size, entry.modified)
    sourceMetadataCache.get(key)?.let { return it }
    val loaded = runInterruptible(usbScanDispatcher) { SourceFiles.metadata(root, entry.path, checkActive) }
    sourceMetadataCache.put(key, loaded)
    return loaded
}

@Composable
private fun SourceThumbnail(root: java.nio.file.Path, entry: SourceEntry) {
    // A rewritten file can retain identical PNG offsets; reset decoded pixels on source changes too.
    key(root, entry) {
        val cached = remember(root, entry) {
            sourceMetadataCache.get(SourceMetadataKey(root.toString(), entry.path.toString(), entry.size, entry.modified))?.thumbnail
        }
        val thumbnail by produceState<dev.snapmaker.reloaded.jobs.EncodedThumbnail?>(cached) {
            if (value != null) return@produceState
            val owner = kotlinx.coroutines.currentCoroutineContext()
            try {
                value = cachedSourceMetadata(root, entry) { owner.ensureActive() }.thumbnail
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { value = null }
        }
        GcodeThumbnail(entry.path, thumbnail, 154.dp, entry.modified) {
            Image(painterResource(R.drawable.stock_file), null, Modifier.size(154.dp))
        }
    }
}

@Composable
private fun SourcePreview(root: java.nio.file.Path, entry: SourceEntry, enabled: Boolean,
    dismiss: () -> Unit, import: (dev.snapmaker.reloaded.controller.BedHeatMode) -> Unit) {
    val context = LocalContext.current
    var lowSpaceAccepted by remember(root, entry) { mutableStateOf(false) }
    var space by remember(root, entry) { mutableStateOf<StorageSpace?>(null) }
    var metadata by remember(root, entry) {
        mutableStateOf(sourceMetadataCache.get(SourceMetadataKey(root.toString(), entry.path.toString(), entry.size, entry.modified)))
    }
    var failed by remember(root, entry) { mutableStateOf(false) }
    LaunchedEffect(root, entry, lowSpaceAccepted) {
        val owner = kotlinx.coroutines.currentCoroutineContext()
        try {
            space = runInterruptible(Dispatchers.IO) { storageSpace(freeSpace(context.filesDir), entry.size) }
            if ((space == StorageSpace.ENOUGH || space == StorageSpace.LOW && lowSpaceAccepted) && metadata == null) {
                metadata = cachedSourceMetadata(root, entry) { owner.ensureActive() }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
    }
    val name = entry.path.fileName.toString()
    val failedMessage = stringResource(R.string.files_preview_failed, name)
    val parsed = metadata
    when {
        failed -> LaunchedEffect(name) {
            android.widget.Toast.makeText(context, failedMessage,
                android.widget.Toast.LENGTH_LONG).show()
            dismiss()
        }
        space == StorageSpace.INSUFFICIENT || space == StorageSpace.LOW && !lowSpaceAccepted -> {
            val low = space == StorageSpace.LOW
            StockAlertDialog(onDismissRequest = dismiss,
                title = { Text(stringResource(if (low) R.string.files_low_system_storage_title else R.string.files_insufficient_system_storage_title)) },
                text = { Text(stringResource(if (low) R.string.files_low_system_storage_desc else R.string.files_insufficient_system_storage_desc)) },
                dismissButton = { TextButton(stockClick(dismiss)) { Text(stringResource(R.string.files_close)) } },
                confirmButton = { if (low) TextButton(stockClick({ lowSpaceAccepted = true })) { Text(stringResource(R.string.stock_continue)) } })
        }
        parsed == null -> StockAlertDialog(onDismissRequest = dismiss, sound = null,
            title = { Text(stringResource(R.string.file_preview_loading)) },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(stockClick(dismiss)) { Text(stringResource(R.string.cancel)) } })
        else -> FileDetailDialog(name, entry.path, entry.size, entry.modified, parsed, dismiss) { bedMode ->
            dev.snapmaker.reloaded.touchscreen.StockPrimaryButton({ import(bedMode) }, Modifier.fillMaxWidth().height(92.dp),
                enabled = enabled) { Text(stringResource(if (LocalWorkType.current == WorkType.FDM) R.string.stock_print else R.string.stock_next)) }
        }
    }
}
