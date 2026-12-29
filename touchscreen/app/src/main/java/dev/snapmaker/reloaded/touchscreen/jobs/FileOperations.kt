package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Application
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import dev.snapmaker.reloaded.touchscreen.rememberVolumeRevision
import dev.snapmaker.reloaded.touchscreen.stockClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.nio.file.Path

@Immutable
internal data class MountedUsb(val root: Path, val writable: Boolean)

/** Read-only drives can be browsed but cannot receive local copies. */
@Composable
internal fun mountedUsb(): MountedUsb? {
    val app = LocalContext.current.applicationContext as Application
    val revision = rememberVolumeRevision(app)
    val root by produceState<MountedUsb?>(null, revision) {
        value = null
        value = try {
            runInterruptible(Dispatchers.IO) {
                StorageSources.discover(app).firstOrNull()?.root?.let { MountedUsb(it, it.toFile().canWrite()) }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }
    return root
}

@Composable
internal fun FileBrowserSelectionActions(
    selecting: Boolean,
    enabled: Boolean,
    hasEntries: Boolean,
    canSelectAll: Boolean,
    canRename: Boolean,
    order: FileOrder,
    onSelectAll: () -> Unit,
    onRename: () -> Unit,
    onOrder: (FileOrder) -> Unit,
    onToggleSelecting: () -> Unit,
) {
    if (selecting) {
        if (canSelectAll) {
            TextButton(stockClick(onSelectAll), enabled = enabled) {
                Text(stringResource(R.string.file_select_all))
            }
        }
        if (canRename) {
            TextButton(stockClick(onRename), enabled = enabled) {
                Text(stringResource(R.string.file_rename))
            }
        }
    }
    FileOrderMenu(order, onOrder)
    FileEditButton(selecting, enabled && hasEntries, onToggleSelecting)
}

@Composable
internal fun FileEditButton(selecting: Boolean, enabled: Boolean, toggle: () -> Unit) {
    IconButton(stockClick(toggle), Modifier.size(68.dp), enabled = enabled) {
        Image(painterResource(if (selecting) R.drawable.stock_files_edit_exit else R.drawable.stock_files_edit),
            stringResource(if (selecting) R.string.cancel else R.string.file_select), Modifier.size(68.dp))
    }
}

@Composable
internal fun ColumnScope.FileGrid(selecting: Boolean, actions: @Composable () -> Unit, content: LazyGridScope.() -> Unit) {
    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        LazyVerticalGrid(GridCells.Fixed(5), Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(19.dp), verticalArrangement = Arrangement.spacedBy(32.dp),
            contentPadding = PaddingValues(end = 18.dp, bottom = if (selecting) 132.dp else 24.dp),
            content = content)
        if (selecting) actions()
    }
}

@Composable
internal fun FileActionBar(toUsb: Boolean, enabled: Boolean, canCopy: Boolean, copy: () -> Unit,
    delete: () -> Unit, cancel: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 48.dp), horizontalArrangement = Arrangement.Center) {
        val background = Modifier.background(Color(0xFF2E2E2E), RoundedCornerShape(12.dp))
        val colors = ButtonDefaults.textButtonColors(contentColor = Color.White, disabledContentColor = Color(0xFF6E6E6E))
        Row(background) {
            TextButton(stockClick(copy), Modifier.size(194.dp, 68.dp), enabled = enabled && canCopy, colors = colors) {
                Text(stringResource(if (toUsb) R.string.files_copy_to_usb else R.string.files_copy_to_local), fontSize = 24.sp, fontWeight = FontWeight.Black)
            }
            TextButton(stockClick(delete), Modifier.size(194.dp, 68.dp), enabled = enabled, colors = colors) {
                Text(stringResource(R.string.stock_delete), fontSize = 24.sp, fontWeight = FontWeight.Black)
            }
        }
        Spacer(Modifier.width(24.dp))
        TextButton(stockClick(cancel), background.size(158.dp, 68.dp), colors = colors) {
            Text(stringResource(R.string.cancel), fontSize = 24.sp, fontWeight = FontWeight.Black)
        }
    }
}

@Composable
internal fun FileCopyStatus(library: JobLibraryViewModel, toUsb: Boolean) {
    val state by library.copyProgress.collectAsStateWithLifecycle()
    val progress = state?.takeIf { it.toUsb == toUsb } ?: return
    progress.prompt?.let { prompt ->
        val overwrite = prompt.collisions.isNotEmpty()
        StockAlertDialog(onDismissRequest = library::cancel,
            title = { Text(stringResource(if (overwrite) R.string.files_replace_title else R.string.files_low_system_storage_title)) },
            text = {
                Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (prompt.lowSpace) Text(stringResource(R.string.files_low_system_storage_desc))
                    if (overwrite) {
                        Text(stringResource(R.string.files_replace_help, prompt.collisions.size))
                        Text(prompt.collisions.joinToString("\n"))
                    }
                }
            },
            confirmButton = { TextButton(stockClick({ library.confirmCopy(prompt) })) {
                Text(stringResource(if (overwrite) R.string.files_replace else R.string.files_continue))
            } },
            dismissButton = { TextButton(stockClick(library::cancel)) { Text(stringResource(R.string.cancel)) } })
        return
    }
    if (progress.done && progress.error == null) {
        val context = LocalContext.current
        val message = stringResource(R.string.files_copy_done, progress.completed)
        LaunchedEffect(progress) {
            android.widget.Toast.makeText(context, message,
                android.widget.Toast.LENGTH_LONG).show()
            library.dismissCopy()
        }
        return
    }
    StockAlertDialog(onDismissRequest = { if (progress.done) library.dismissCopy() else library.cancel() }, sound = null,
        title = { Text(stringResource(if (toUsb) R.string.files_copying_to_usb else R.string.files_copying_to_local)) },
        text = {
            if (progress.error != null) Text(stringResource(R.string.files_copy_failed, progress.completed, progress.error))
            else Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (progress.total > 0) Text(stringResource(R.string.files_copy_progress, progress.completed, progress.total))
                if (progress.size > 0L) LinearProgressIndicator(
                    progress = { (progress.bytes.toFloat() / progress.size).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            if (progress.done) TextButton(stockClick(library::dismissCopy)) { Text(stringResource(R.string.files_close)) }
            else TextButton(stockClick(library::cancel)) { Text(stringResource(R.string.cancel)) }
        })
}

@Composable
internal fun EmptyFileList(missingDrive: Boolean = false) {
    Column(Modifier.fillMaxSize().padding(bottom = 24.dp).background(Color.Black, RoundedCornerShape(16.dp)),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Image(painterResource(R.drawable.stock_file), null, Modifier.size(148.dp))
        if (missingDrive) {
            Text(stringResource(R.string.storage_browser_no_drives), Modifier.padding(top = 24.dp),
                style = MaterialTheme.typography.headlineSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            Text(stringResource(R.string.storage_browser_unsupported_help), Modifier.padding(top = 16.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else Text(stringResource(R.string.stock_empty_files), Modifier.padding(top = 24.dp))
    }
}

@Composable
internal fun BrowserCard(name: String, description: String, enabled: Boolean, selecting: Boolean, checked: Boolean,
    onClick: () -> Unit, preview: @Composable () -> Unit) {
    Column(Modifier.widthIn(max = 218.dp).clickable(enabled = enabled, onClick = stockClick(onClick))) {
        Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFF303030)) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
                preview()
                if (selecting) FileSelectionMark(checked, Modifier.align(Alignment.TopEnd))
            }
        }
        Text(name, Modifier.fillMaxWidth().padding(top = 13.dp), color = Color(0xFFF0F0F0),
            style = LocalTextStyle.current.copy(lineBreak = LineBreak.Heading), fontSize = 24.sp, lineHeight = 28.sp,
            minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(description, Modifier.padding(top = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontSize = 20.sp, lineHeight = 24.sp, color = Color(0xFF6E6E6E))
    }
}
