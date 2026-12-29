package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.control.EmergencyStopPhase
import dev.snapmaker.reloaded.control.HotendReplacementPhase
import dev.snapmaker.reloaded.control.ModuleReplacementPhase
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintViewModel
import kotlinx.coroutines.flow.first

/** Connect once after our window is foreground; screen changes keep the service-owned session. */
@Composable
internal fun machineStartup(): FlameRecovery? {
    val app = LocalContext.current.applicationContext as Application
    val factory = remember(app) { ViewModelProvider.AndroidViewModelFactory(app) }
    val model: MachinePrintViewModel = viewModel(factory = factory)
    val bound by model.service.collectAsStateWithLifecycle()
    val service = bound ?: return null
    LifecycleResumeEffect(service) {
        service.startMachine()
        onPauseOrDispose { }
    }
    val state by service.connection.state.collectAsStateWithLifecycle()
    dev.snapmaker.reloaded.touchscreen.settings.UpdateOverlay(service.updates, state.snapshot?.product)
    val update by service.updates.state.collectAsStateWithLifecycle()
    val routeError by service.routeError.collectAsStateWithLifecycle()
    val emergency by service.emergencyStop.state.collectAsStateWithLifecycle()
    val replacement by service.hotendReplacement.state.collectAsStateWithLifecycle()
    val module by service.moduleReplacement.state.collectAsStateWithLifecycle()
    LaunchedEffect(module.phase) {
        if (module.phase == ModuleReplacementPhase.RECONNECT_REQUIRED) {
            service.moduleReplacement.state.first { !it.busy }
            service.connectMachine()
        }
    }
    LaunchedEffect(emergency.phase, replacement.phase) {
        if (emergency.phase == EmergencyStopPhase.RECONNECT_REQUIRED ||
            replacement.phase == HotendReplacementPhase.RECONNECT_REQUIRED) service.connectMachine()
    }
    val flame by service.flameRestart.collectAsStateWithLifecycle()
    val error = if (flame == FlameRestart.READY && !service.updates.blocksConnection && update.step == null) routeError ?: state.error else null
    var dismissed by remember { mutableStateOf<String?>(null) }
    if (error == null) dismissed = null
    if (error != null && dismissed != error) StockAlertDialog(onDismissRequest = { dismissed = error },
        title = { Text(stringResource(R.string.connection_error)) }, text = { Text(error) },
        confirmButton = { TextButton({ service.connectMachine() }) { Text(stringResource(R.string.connection_retry)) } },
        dismissButton = { TextButton({ dismissed = error }) { Text(stringResource(R.string.settings_dismiss)) } })
    return remember(service, flame) { FlameRecovery(flame, service::restartAfterFlame, service::dismissFlameResult) }
}
