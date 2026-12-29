package dev.snapmaker.reloaded.touchscreen.settings

import android.app.Application
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintViewModel
import dev.snapmaker.reloaded.touchscreen.updates.*
import dev.snapmaker.reloaded.touchscreen.updates.UpdateComponent.*
import dev.snapmaker.reloaded.firmware.ControllerFlasher
import dev.snapmaker.reloaded.firmware.FirmwareBundle
import dev.snapmaker.reloaded.firmware.FirmwareFiles
import java.io.File
import java.nio.file.Path

@Composable
private fun rememberUpdates(): MachineUpdates? {
    val app = LocalContext.current.applicationContext as Application
    val binding: MachinePrintViewModel = viewModel(factory = remember(app) { ViewModelProvider.AndroidViewModelFactory(app) })
    val service by binding.service.collectAsStateWithLifecycle()
    return service?.updates
}

@Composable
internal fun rememberReleaseImport(): ((File) -> Unit)? = rememberUpdates()?.let { it::importLocal }

@Composable
internal fun FirmwareUpdates(product: ProductInfo?, version: String, details: () -> Unit) {
    val updates = rememberUpdates() ?: return
    val state by updates.state.collectAsStateWithLifecycle()
    val release = state.release
    val available = release?.available(updates.code, product).orEmpty()
    val pending = updates.blocksConnection
    val controller = state.bootloader ?: product
    val busy = state.step != null
    var review by remember(release) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 48.dp, vertical = 30.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.up_current, version), Modifier.weight(1f), fontSize = 28.sp)
            TextButton(onClick = stockClick(details)) { Text(stringResource(R.string.fw_details), fontSize = 24.sp) }
        }
        StockSettingsDivider()
        val message = state.message
        val status = when {
            state.step == UpdateStep.CHECKING -> stringResource(R.string.up_checking)
            message != null -> stringResource(message)
            state.bootloader != null -> stringResource(R.string.up_recovery)
            pending -> stringResource(R.string.up_interrupted)
            release == null -> stringResource(R.string.up_source)
            available.isNotEmpty() -> stringResource(R.string.up_available, release.versionName)
            product == null -> stringResource(R.string.up_waiting)
            else -> stringResource(R.string.up_latest)
        }
        Text(status, Modifier.padding(vertical = 12.dp), fontSize = 26.sp, lineHeight = 34.sp,
            textAlign = TextAlign.Center, color = if (pending) Color(0xFFFFAB00) else Color.White)
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            StockSecondaryButton(if (pending) updates::retryProbe else updates::checkLatest, enabled = !busy) {
                Text(stringResource(if (pending) R.string.up_retry else R.string.up_find), fontSize = 24.sp)
            }
            if (release != null && !pending && available.isNotEmpty()) {
                StockPrimaryButton({ review = true }, enabled = !busy) {
                    Text(stringResource(R.string.up_review), fontSize = 24.sp)
                }
            }
        }
        if (!pending && controller == null) StockSecondaryButton(updates::retryProbe, enabled = !busy) {
            Text(stringResource(R.string.up_retry), fontSize = 24.sp)
        }
        if (release != null && controller != null && updates.canRepair(release, controller)) {
            RecoveryButton(controller, release.controllerVersion, false, !busy) {
                updates.recoverSigned(controller, release)
            }
        }
        Text(stringResource(R.string.up_usb), color = Color(0xFFC9C9C9), fontSize = 22.sp, lineHeight = 30.sp)
        StockSettingsDivider()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val label = stringResource(R.string.up_auto)
            Text(label, Modifier.weight(1f), fontSize = 26.sp)
            StockSettingsSwitch(label, state.automatic, !pending && !busy, updates::automatic)
        }
    }
    if (review && release != null && !busy) UpdateReview(updates, release, version, product,
        available) { review = false }
}

@Composable
private fun UpdateReview(updates: MachineUpdates, release: ReleaseInfo, version: String,
    product: ProductInfo?, available: Set<UpdateComponent>, close: () -> Unit) {
    var selected by remember(available) { mutableStateOf(available) }
    StockConfirmDialog(stringResource(R.string.up_available, release.versionName),
        confirmLabel = stringResource(if (release.localComponents == null) R.string.up_download else R.string.up_install), confirmEnabled = selected.isNotEmpty(),
        onConfirm = { close(); updates.install(release, selected) }, onDismiss = close,
        textContent = {
            Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                for (component in available) {
                    val screen = component == TOUCHSCREEN
                    val label = stringResource(if (screen) R.string.up_screen else R.string.up_controller)
                    val from = if (screen) version else product?.firmwareVersion ?: "—"
                    val to = if (screen) release.versionName else release.controllerVersion
                    val size = Formatter.formatShortFileSize(LocalContext.current, release.asset(component).size)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("$label  $from → $to · $size", Modifier.weight(1f), fontSize = 23.sp)
                        if (available.size > 1) StockSettingsSwitch(label, component in selected) {
                            selected = if (it) selected + component else selected - component
                        }
                    }
                }
                Text(stringResource(R.string.up_notice))
                if (CONTROLLER in selected) Text(stringResource(if (TOUCHSCREEN in selected) R.string.up_next
                    else R.string.up_warning), color = Color(0xFFFFAB00))
                if (release.notes.isNotBlank()) {
                    Text(stringResource(R.string.up_notes), color = Color.White)
                    Text(release.notes, textAlign = TextAlign.Start, fontSize = 22.sp, lineHeight = 30.sp)
                }
            }
        })
}

@Composable
internal fun UpdateOverlay(updates: MachineUpdates, product: ProductInfo?) {
    val state by updates.state.collectAsStateWithLifecycle()
    val step = state.step
    val release = state.release
    if (step != null && step != UpdateStep.CHECKING) {
        val message = when (step) {
            UpdateStep.DOWNLOADING -> stringResource(R.string.up_downloading, state.percent)
            UpdateStep.FLASHING -> stringResource(R.string.up_flashing, state.percent)
            UpdateStep.INSTALLING -> stringResource(R.string.up_installing)
            UpdateStep.RECONNECTING -> stringResource(R.string.up_reconnecting)
            else -> stringResource(R.string.up_preparing)
        }
        StockAlertDialog({}, confirmButton = {
            if (step == UpdateStep.DOWNLOADING) TextButton(onClick = updates::cancelDownload) {
                Text(stringResource(R.string.cancel))
            }
        }, title = { Text(message) }, sound = null, text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)) {
                CircularProgressIndicator()
                Text(stringResource(R.string.up_keep_power))
            }
        })
    } else if (state.continuation && release != null && product != null) {
        if (updates.continueOn(product) && CONTROLLER in release.available(updates.code, product)) {
            StockConfirmDialog(stringResource(R.string.up_continue), stringResource(R.string.up_warning),
                stringResource(R.string.up_controller_install), onConfirm = {
                    updates.dismissContinuation()
                    updates.install(release, setOf(CONTROLLER))
                }, onDismiss = updates::dismissContinuation)
        } else LaunchedEffect(Unit) { updates.dismissContinuation() }
    }
}

@Composable
internal fun StockControllerRecovery(files: FirmwareFiles, path: Path, bundle: FirmwareBundle,
    product: ProductInfo?, close: () -> Unit) {
    val target = ControllerFlasher.stockController(bundle)?.controller ?: return
    val updates = rememberUpdates() ?: return
    val state by updates.state.collectAsStateWithLifecycle()
    val expected = state.bootloader ?: product
    if (expected == null) {
        Text(stringResource(R.string.up_stock_probe))
        StockSecondaryButton({ close(); updates.retryProbe() }, enabled = state.step == null) {
            Text(stringResource(R.string.up_retry))
        }
    } else RecoveryButton(expected, target.version, true, state.step == null) {
        close()
        updates.recoverStock(expected, files, path)
    }
}

@Composable
private fun RecoveryButton(expected: ProductInfo, target: String, stock: Boolean, enabled: Boolean, confirm: () -> Unit) {
    val action = recoveryAction(expected, target) ?: return
    var review by remember(expected, target) { mutableStateOf(false) }
    val label = stringResource(when (action) {
        RecoveryAction.REINSTALL -> R.string.up_reinstall
        RecoveryAction.ROLLBACK -> R.string.up_rollback
        RecoveryAction.RESTORE -> R.string.up_repair
    })
    StockSecondaryButton({ review = true }, enabled = enabled) {
        Text("$label · $target", fontSize = 24.sp)
    }
    if (review && enabled) StockConfirmDialog(label, confirmLabel = label, onDismiss = { review = false },
        onConfirm = { review = false; confirm() }, textContent = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(R.string.up_target, expected.serialNumber, expected.firmwareVersion, target))
                Text(stringResource(if (stock) R.string.up_stock_warning else R.string.up_signed_warning))
                if (action == RecoveryAction.ROLLBACK || ControllerFlasher.isBootloader(expected))
                    Text(stringResource(R.string.up_rollback_warning), color = Color(0xFFFFAB00))
                Text(stringResource(R.string.up_warning), color = Color(0xFFFFAB00))
            }
        })
}
