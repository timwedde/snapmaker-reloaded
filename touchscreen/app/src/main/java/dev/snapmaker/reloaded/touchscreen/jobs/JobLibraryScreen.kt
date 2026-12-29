package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog as AlertDialog
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.touchscreen.stockClick
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.touchscreen.R

val LocalWorkType = staticCompositionLocalOf { WorkType.FDM }

private data class LocalItem(val key: String, val name: String, val files: List<StoredJob>,
    val folders: List<LocalFolder> = emptyList()) {
    val directory = key.startsWith("folder/")
    val modified = maxOf(files.maxOfOrNull { it.modified } ?: 0L, folders.maxOfOrNull { it.modified } ?: 0L)
}

private fun localItems(jobs: List<StoredJob>, folders: List<LocalFolder>, folder: String): List<LocalItem> {
    val prefix = if (folder.isEmpty()) "" else "$folder/"
    fun child(path: String) = path.removePrefix(prefix).substringBefore('/')
    val children = jobs.filter { it.folder.startsWith(prefix) }.groupBy { child(it.folder) }
    val nested = folders.filter { it.path.startsWith(prefix) }.groupBy { child(it.path) }
    return (children.keys + nested.keys).filter { it.isNotEmpty() }.map { name ->
        LocalItem("folder/$name", name, children[name].orEmpty(), nested[name].orEmpty())
    } + jobs.filter { it.folder == folder }.map { LocalItem(it.id, it.displayName, listOf(it)) }
}

@Composable
fun JobLibraryScreen(state: JobLibraryState, import: () -> Unit,
    remove: (StoredJob) -> Unit = {}, cancel: () -> Unit = {},
    rename: (StoredJob, String) -> Unit = { _, _ -> }, removeAll: (List<StoredJob>) -> Unit = {},
    modificationAllowed: Boolean = true, tools: (@Composable (() -> Unit) -> Unit)? = null, actions: @Composable (StoredJob, dev.snapmaker.reloaded.controller.BedHeatMode) -> Unit = { _, _ -> }) {
    val type = LocalWorkType.current
    var removal by remember(type) { mutableStateOf<List<LocalItem>?>(null) }
    var renaming by remember(type) { mutableStateOf<StoredJob?>(null) }
    var selecting by remember(type) { mutableStateOf(false) }
    var checked by remember(type) { mutableStateOf(setOf<String>()) }
    var selected by rememberSaveable(type) { mutableStateOf<String?>(null) }
    val library: JobLibraryViewModel = viewModel()
    val order = library.order
    var folder by rememberSaveable(type) { mutableStateOf("") }
    val jobs = remember(state.jobs, type) { state.jobs.filter { it.identity.workType == type } }
    val entries = remember(jobs, state.folders, type, order, folder) {
        localItems(jobs, state.folders.filter { it.type == type }, folder).sortedWith(order.comparator(LocalItem::name, LocalItem::modified))
    }
    fun clearSelection() { selecting = false; checked = emptySet() }
    fun up() { folder = folder.substringBeforeLast('/', ""); clearSelection() }
    androidx.activity.compose.BackHandler(selecting || folder.isNotEmpty()) { if (selecting) clearSelection() else up() }
    LaunchedEffect(entries) {
        checked = checked.intersect(entries.map { it.key }.toSet())
        removal = removal?.takeIf { entries.containsAll(it) }
        if (entries.isEmpty()) clearSelection()
    }
    val chosen = remember(entries, checked) { entries.filter { it.key in checked } }
    val enabled = !state.busy && modificationAllowed
    val drive = mountedUsb()
    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp)) {
        FileBrowserToolbar(usb = false, showUsb = drive != null, tools = tools, selectUsb = { clearSelection(); import() },
            enabled = enabled, up = if (folder.isNotEmpty()) ::up else null) {
            val renameTarget = chosen.singleOrNull()?.takeUnless { it.directory }
            FileBrowserSelectionActions(
                selecting = selecting,
                enabled = enabled,
                hasEntries = entries.isNotEmpty(),
                canSelectAll = chosen.isNotEmpty() && chosen.size < entries.size,
                canRename = renameTarget != null,
                order = order,
                onSelectAll = { checked = entries.map { it.key }.toSet() },
                onRename = { renameTarget?.let { renaming = it.files.single() } },
                onOrder = { library.order = it },
                onToggleSelecting = { if (selecting) clearSelection() else selecting = true },
            )
        }
        Spacer(Modifier.height(32.dp))
        if (state.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.preparing_files))
                TextButton(stockClick(cancel), enabled = state.canCancel) { Text(stringResource(R.string.cancel)) }
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (entries.isEmpty() && !state.busy) EmptyFileList()
        else FileGrid(selecting, actions = {
            val root = drive?.takeIf { it.writable }?.root
            FileActionBar(toUsb = true, enabled = enabled && chosen.isNotEmpty(), canCopy = root != null,
                copy = {
                    library.copyToUsb(requireNotNull(root), folder, chosen.flatMap { it.files }, chosen.flatMap { it.folders })
                    clearSelection()
                }, delete = { removal = chosen }, cancel = ::clearSelection)
        }) {
            items(entries, key = { it.key }) { entry ->
                val job = if (entry.directory) null else entry.files.single()
                BrowserCard(entry.name, rememberFileDescription(job?.identity?.originalBytes, entry.modified), !state.busy,
                    selecting, entry.key in checked, onClick = {
                        if (selecting) checked = if (entry.key in checked) checked - entry.key else checked + entry.key
                        else if (job != null) selected = job.id
                        else folder = if (folder.isEmpty()) entry.name else "$folder/${entry.name}"
                    }) {
                    if (job != null) FilePreview(job, 154.dp)
                    else Image(painterResource(R.drawable.stock_folder), null, Modifier.size(154.dp))
                }
            }
        }
    }
    FileCopyStatus(library, toUsb = true)
    jobs.firstOrNull { it.id == selected }?.let { job ->
        FileDetailDialog(job.displayName, job.directory.resolve("original.gcode"), job.identity.originalBytes,
            job.modified, job.metadata, dismiss = { selected = null }) { bedMode -> actions(job, bedMode) }
    }

    renaming?.let { job ->
        dev.snapmaker.reloaded.touchscreen.settings.TextKeyboard(stringResource(R.string.file_rename), job.displayName, stringResource(R.string.file_name_help),
            valid = { SourceFiles.validName(it) && WorkType.fromFileName(it) == type }, onDismiss = { renaming = null }, onDone = { renaming = null; rename(job, it) })
    }
    removal?.let { selection ->
        val files = selection.flatMap { it.files }
        val folders = selection.flatMap { it.folders }
        AlertDialog(
            onDismissRequest = { removal = null },
            title = { Text(stringResource(R.string.remove_file_title)) },
            text = {
                Text(when {
                    selection.any { it.directory } -> stringResource(R.string.files_delete_folder)
                    files.size == 1 -> stringResource(R.string.remove_file_help, files.single().displayName)
                    else -> stringResource(R.string.file_delete_many_help, files.size)
                })
            },
            confirmButton = {
                TextButton(stockClick({
                    removal = null
                    selected = null
                    clearSelection()
                    when {
                        folders.isNotEmpty() -> library.removeSelection(files, folders)
                        files.size == 1 -> remove(files.single())
                        else -> removeAll(files)
                    }
                }), enabled = enabled && entries.containsAll(selection)) { Text(stringResource(R.string.stock_delete)) }
            },
            dismissButton = { TextButton(stockClick({ removal = null })) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun FilePreview(job: StoredJob, size: androidx.compose.ui.unit.Dp) {
    JobThumbnail(job, size) {
        Image(painterResource(R.drawable.stock_file), stringResource(R.string.file_thumbnail), Modifier.size(size))
    }
}

@Composable
internal fun FileSelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    Image(painterResource(if (selected) R.drawable.stock_file_checked else R.drawable.stock_file_unchecked),
        null, modifier.size(68.dp))
}

/** Stock keeps Local and USB in one toolbar; nested USB folders replace tabs with Back. */
@Composable
internal fun FileBrowserToolbar(usb: Boolean, showUsb: Boolean, selectUsb: () -> Unit,
    selectLocal: () -> Unit = {}, tools: (@Composable (() -> Unit) -> Unit)? = null,
    enabled: Boolean, up: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit) {
    Box(Modifier.fillMaxWidth().height(80.dp)) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (up != null) {
                TextButton(stockClick(up), enabled = enabled) {
                    Image(painterResource(R.drawable.stock_back), null, Modifier.size(40.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.stock_back))
                }
            } else {
                var toolsOpen by remember { mutableStateOf(false) }
                val options = stringResource(R.string.stock_file_options)
                Box {
                    FileTab(R.string.stock_local, !usb, tools != null || enabled,
                        if (tools != null) Modifier.semantics { contentDescription = options } else Modifier) {
                        if (tools != null) toolsOpen = true else selectLocal()
                    }
                    if (tools != null) DropdownMenu(toolsOpen, onDismissRequest = { toolsOpen = false }) {
                        tools { toolsOpen = false }
                    }
                }
                if (showUsb) FileTab(R.string.stock_usb, usb, enabled, onClick = selectUsb)
            }
            Spacer(Modifier.weight(1f))
            actions()
            Spacer(Modifier.width(8.dp))
        }
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), thickness = 3.dp, color = Color(0xFF212121))
        if (up == null) Box(Modifier.align(Alignment.BottomStart)
            .padding(start = (if (usb) 111 else 14).dp).size(68.dp, 3.dp).background(MaterialTheme.colorScheme.primary))
    }
}

@Composable
private fun FileTab(label: Int, active: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    TextButton(stockClick(onClick), enabled = enabled,
        modifier = modifier.widthIn(min = 97.dp).fillMaxHeight().semantics { selected = active }) {
        Text(stringResource(label), style = MaterialTheme.typography.titleLarge,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    }
}
