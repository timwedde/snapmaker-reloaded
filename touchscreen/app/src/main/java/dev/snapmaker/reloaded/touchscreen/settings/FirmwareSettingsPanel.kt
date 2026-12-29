package dev.snapmaker.reloaded.touchscreen.settings

import android.app.Application
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.firmware.*
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.DashboardViewModel
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.moduleName
import dev.snapmaker.reloaded.touchscreen.rememberStoragePermission
import dev.snapmaker.reloaded.touchscreen.rememberVolumeRevision
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.collectProjectedWithLifecycle
import dev.snapmaker.reloaded.touchscreen.jobs.FileOrder
import dev.snapmaker.reloaded.touchscreen.jobs.FileOrderMenu
import dev.snapmaker.reloaded.touchscreen.jobs.StorageSources
import kotlinx.coroutines.*
import java.nio.file.Path

@Composable
internal fun FirmwareSettingsPanel(product: ProductInfo?) {
    val app = LocalContext.current.applicationContext as Application
    val version = remember(app) { app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty() }
    val model: DashboardViewModel = viewModel()
    val recovery by model.state.collectProjectedWithLifecycle { it.controllerState?.mode == ControllerMode.FIRMWARE_UPGRADE }
    var browse by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    val controller = product?.firmwareVersion?.takeIf { it.isNotBlank() } ?: "—"
    StockSettingsHeader(stringResource(R.string.fw_version, controller)) {
        Text(stringResource(R.string.fw_local), Modifier.clickable(onClick = stockClick({ browse = true }))
            .padding(horizontal = 32.dp, vertical = 20.dp), color = Color(0xFF1A6AF5), fontSize = 28.sp)
    }
    if (recovery) {
        Text(stringResource(R.string.fw_recovery), Modifier.padding(32.dp), color = Color(0xFFFFAB00), fontSize = 24.sp)
    } else FirmwareUpdates(product, version) { details = true }
    if (details) StockAlertDialog(onDismissRequest = { details = false },
        title = { Text(stringResource(R.string.fw_details)) },
        confirmButton = { TextButton(stockClick({ details = false })) { Text(stringResource(R.string.files_close)) } },
        text = {
            val snapshot by model.state.collectProjectedWithLifecycle { it.snapshot }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                FirmwareVersion(stringResource(R.string.settings_controller_version_label), controller)
                FirmwareVersion(stringResource(R.string.settings_app_version_label), version)
                snapshot?.modules?.filter { it.status == 2 }?.forEach {
                    FirmwareVersion(moduleName(it.deviceId), it.firmwareVersion)
                }
                Text(stringResource(R.string.fw_offline), fontSize = 24.sp, lineHeight = 32.sp)
            }
        })
    if (browse) FirmwareBrowser(app, product) { browse = false }
}

@Composable
private fun FirmwareVersion(label: String, version: String?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Text(label, Modifier.weight(1f), color = Color(0xFFC9C9C9), fontSize = 26.sp)
        Text(version?.takeIf { it.isNotBlank() } ?: "—", color = Color.White, fontSize = 26.sp)
    }
}

@Composable
private fun FirmwareBrowser(app: Application, product: ProductInfo?, close: () -> Unit) {
    val importRelease = rememberReleaseImport()
    val (granted, requestPermission) = rememberStoragePermission(StorageSources.requiresPermission, app)
    val volumeRevision = rememberVolumeRevision(app)
    var retryRevision by remember { mutableIntStateOf(0) }
    // A media change invalidates both the selection and any inspection of the old volume.
    key(volumeRevision, retryRevision, granted) {
        var order by remember { mutableStateOf(FileOrder.NAME_ASCENDING) }
        var discovering by remember { mutableStateOf(granted) }
        var folder by remember { mutableStateOf<Path?>(null) }
        var selected by remember { mutableStateOf<Path?>(null) }
        var volume by remember { mutableStateOf<FirmwareFiles?>(null) }
        var error by remember { mutableIntStateOf(0) }
        LaunchedEffect(granted) {
            if (granted) try {
                volume = runInterruptible(Dispatchers.IO) { StorageSources.discover(app).firstOrNull()?.let { FirmwareFiles(it.root) } }
                discovering = false
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = R.string.fw_read_error }
        }
        val files = volume
        val directory = folder ?: files?.root
        val image = selected
        val back: () -> Unit = {
            when {
                image != null -> selected = null
                directory != null && directory != files?.root -> {
                    error = 0
                    folder = directory.parent
                }
                else -> close()
            }
        }
        Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column {
                    StockPageHeader(stringResource(if (image == null) R.string.stock_files else R.string.fw_local),
                        back, height = 104.dp, titleWeight = FontWeight.Normal)
                    if (image == null) FirmwareToolbar(files != null, order, { order = it }) { retryRevision++ }
                    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(22.dp, Alignment.CenterVertically)) {
                        when {
                            !granted -> StockPrimaryButton(requestPermission) {
                                Text(stringResource(R.string.storage_browser_allow))
                            }
                            error != 0 -> FirmwareFailure(error) { retryRevision++ }
                            discovering -> CircularProgressIndicator()
                            files == null || directory == null -> FirmwareEmpty()
                            image != null -> FirmwareInspection(files, image, product, back, close)
                            else -> key(directory) {
                                var entries by remember { mutableStateOf<List<FirmwareFile>?>(null) }
                                val sort = order
                                LaunchedEffect(directory, sort) {
                                    try {
                                        entries = runInterruptible(Dispatchers.IO) {
                                            val list = files.list(directory, includeManifest = importRelease != null)
                                            if (sort == FileOrder.NAME_ASCENDING) return@runInterruptible list
                                            val dates = if (sort == FileOrder.DATE_ASCENDING || sort == FileOrder.DATE_DESCENDING)
                                                list.associateWith { it.path.toFile().lastModified() } else emptyMap()
                                            list.sortedWith(compareBy<FirmwareFile> { !it.directory }.then(
                                                sort.comparator<FirmwareFile>({ it.path.fileName.toString() }, { dates.getValue(it) })))
                                        }
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { error = R.string.fw_read_error }
                                }
                                if (directory != files.root) Text(files.root.relativize(directory).toString(), Modifier.fillMaxWidth().padding(top = 20.dp), fontSize = 26.sp)
                                when {
                                    entries == null -> CircularProgressIndicator()
                                    entries.isNullOrEmpty() -> FirmwareEmpty()
                                    else -> LazyColumn(Modifier.fillMaxSize()) {
                                        items(entries.orEmpty(), key = { it.path.toString() }) { entry ->
                                            Row(Modifier.fillMaxWidth().height(100.dp).clickable(onClick = stockClick({
                                                when {
                                                    entry.directory -> folder = entry.path
                                                    entry.path.fileName.toString() == "manifest.json" -> {
                                                        importRelease?.invoke(directory.toFile())
                                                        close()
                                                    }
                                                    else -> selected = entry.path
                                                }
                                            })), verticalAlignment = Alignment.CenterVertically) {
                                                Image(painterResource(if (entry.directory) R.drawable.stock_folder else R.drawable.stock_firmware_bin),
                                                    null, Modifier.size(60.dp))
                                                Text(entry.path.fileName.toString(), Modifier.padding(start = 24.dp), fontSize = 28.sp)
                                            }
                                            StockSettingsDivider()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FirmwareToolbar(usb: Boolean, order: FileOrder, select: (FileOrder) -> Unit, refresh: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val blue = Color(0xFF1A41F5)
    Box(Modifier.fillMaxWidth().padding(horizontal = 48.dp).height(80.dp)) {
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(Color(0xFF212121)))
        Row(Modifier.fillMaxSize().padding(start = 14.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(IntrinsicSize.Max).fillMaxHeight()) {
                Text(stringResource(if (usb) R.string.stock_usb else R.string.stock_local),
                    Modifier.align(Alignment.Center), fontWeight = FontWeight.Bold, color = blue, fontSize = 28.sp)
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(blue))
            }
            Spacer(Modifier.weight(1f))
            FileOrderMenu(order, select)
            Spacer(Modifier.width(8.dp))
            Box {
                IconButton(stockClick({ menu = true }), Modifier.size(68.dp)) {
                    Image(painterResource(R.drawable.stock_files_edit), stringResource(R.string.stock_file_options), Modifier.size(68.dp))
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.fw_refresh)) },
                        onClick = stockClick({ menu = false; refresh() }))
                }
            }
        }
    }
}

@Composable
private fun FirmwareEmpty() {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(32.dp)) {
        Image(painterResource(R.drawable.stock_file), null, Modifier.size(148.dp))
        Text(stringResource(R.string.fw_empty), color = Color(0xFF6E6E6E), fontSize = 28.sp)
    }
}

@Composable
private fun FirmwareFailure(message: Int, retry: () -> Unit) {
    Image(painterResource(R.drawable.stock_firmware_failure), null, Modifier.size(112.dp))
    Text(stringResource(message), fontSize = 26.sp, lineHeight = 34.sp)
    StockPrimaryButton(retry) { Text(stringResource(R.string.fw_retry)) }
}

@Composable
private fun FirmwareInspection(files: FirmwareFiles, path: Path, product: ProductInfo?, back: () -> Unit, close: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    key(attempt) {
        var progress by remember { mutableIntStateOf(0) }
        var result by remember { mutableStateOf<FirmwareBundle?>(null) }
        var error by remember { mutableIntStateOf(0) }
        LaunchedEffect(path) {
            try {
                result = withContext(Dispatchers.IO) {
                    files.inspect(path, { progress = it }) { ensureActive() }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: IllegalArgumentException) { error = R.string.fw_invalid }
            catch (_: java.nio.charset.CharacterCodingException) { error = R.string.fw_invalid }
            catch (_: Exception) { error = R.string.fw_read_error }
        }
        val bundle = result
        Text(path.fileName.toString(), fontSize = 28.sp, maxLines = 2)
        when {
            error != 0 -> FirmwareFailure(error) { attempt++ }
            bundle == null -> {
                Text(stringResource(R.string.fw_checking) + "  $progress%", fontSize = 26.sp)
                LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth(0.7f).height(12.dp))
                StockSecondaryButton(back) { Text(stringResource(R.string.cancel)) }
            }
            else -> Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)) {
                FirmwareVersion(stringResource(R.string.fw_package), bundle.version)
                StockControllerRecovery(files, path, bundle, product, close)
                Text(stringResource(R.string.fw_limit), color = Color(0xFFFFAB00), fontSize = 23.sp, lineHeight = 31.sp)
                bundle.payloads.forEach { payload ->
                    StockSettingsDivider()
                    val label = when (payload.entry.kind) {
                        PayloadKind.CONTROLLER -> stringResource(R.string.fw_controller_checked)
                        PayloadKind.TOUCHSCREEN_APK -> stringResource(R.string.settings_app_version_label)
                        PayloadKind.MODULES -> stringResource(R.string.fw_modules)
                        PayloadKind.SECONDARY -> stringResource(R.string.fw_secondary)
                        null -> stringResource(R.string.fw_unknown, payload.entry.type)
                    }
                    FirmwareVersion(label, listOfNotNull(payload.controller?.version, "${payload.entry.length} B").joinToString(" · "))
                    Text("SHA-256  ${payload.sha256}", color = Color(0xFFC9C9C9), fontSize = 20.sp)
                }
            }
        }
    }
}
