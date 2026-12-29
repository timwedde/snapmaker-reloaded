package dev.snapmaker.reloaded.touchscreen.settings

import android.app.Application
import android.os.Environment
import android.os.StatFs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.machine.DashboardState
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.jobs.StorageSources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.stringResource

internal enum class SettingsAction { USB, LUBAN, CLEAR, RESET, DEVELOPER, WORKING, RESULT }

internal class SettingsActions(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val logs = SettingsLogs(app.cacheDir.toPath())
    var dialog by mutableStateOf<SettingsAction?>(null)
    var message by mutableIntStateOf(R.string.settings_action_failed)
    var argument by mutableStateOf<Any>("")
    var storage by mutableStateOf("—")

    fun refreshStorage() {
        viewModelScope.launch {
            storage = withContext(Dispatchers.IO) {
                val fs = StatFs(Environment.getDataDirectory().path)
                "${fs.availableBytes / 1048576} MB/${fs.totalBytes / 1048576} MB"
            }
        }
    }

    fun result(label: Int, value: Any = "") {
        message = label
        argument = value
        dialog = SettingsAction.RESULT
    }

    fun confirmReset(reset: suspend () -> Int) {
        if (dialog != SettingsAction.RESET) return
        dialog = SettingsAction.WORKING
        viewModelScope.launch {
            result(try { reset() } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { R.string.reset_uncertain })
        }
    }

    fun runAction(action: SettingsAction, version: String, dashboard: StateFlow<DashboardState>) {
        if (dialog == SettingsAction.WORKING) return
        dialog = SettingsAction.WORKING
        viewModelScope.launch {
            val (label, value) = withContext(Dispatchers.IO) {
                try {
                    val state = dashboard.value
                    when (action) {
                        SettingsAction.CLEAR -> if (state.idleForMaintenance()) {
                            R.string.settings_action_cleared to logs.clear()
                        } else R.string.settings_action_busy to ""
                        // Stock S30SettingsAboutViewModel.exportLogsToRemote always reports ON_FAIL_NO_REMOTE.
                        SettingsAction.LUBAN -> R.string.settings_action_no_luban to ""
                        SettingsAction.USB -> {
                            val root = StorageSources.discover(app).firstOrNull()?.root
                            if (root == null) R.string.settings_action_no_usb to ""
                            else {
                                val screen = "App $version\n${state.connection}\n${state.diagnostics}\n" + latencyLog()
                                val controller = buildString {
                                    appendLine(state.controllerState)
                                    appendLine(state.snapshot?.product?.firmwareVersion)
                                    state.snapshot?.modules?.forEach { appendLine("Module ${it.deviceId}: ${it.status}") }
                                    appendLine(state.snapshot?.fdm)
                                    appendLine(state.snapshot?.beds)
                                    appendLine(state.faults)
                                }
                                R.string.settings_action_export_ok to logs.export(root, screen, controller)
                            }
                        }
                        else -> error("Invalid settings operation")
                    }
                } catch (_: Exception) {
                    R.string.settings_action_failed to ""
                }
            }
            result(label, value)
            refreshStorage()
        }
    }
}

/** Only this process and the app's timing tag. Never include network credentials or job contents. */
private fun latencyLog(): String = try {
    val process = ProcessBuilder("logcat", "-d", "-t", "500", "--pid=${android.os.Process.myPid()}",
        "ArtisanLatency:D", "*:S").start()
    try {
        process.inputStream.bufferedReader().use { it.readText() }
    } finally {
        process.destroy()
    }
} catch (_: java.io.IOException) {
    "Timing log unavailable"
}

private fun DashboardState.idleForMaintenance() = connection == ConnectionState.CONNECTED &&
    controllerState?.mode == ControllerMode.IDLE && controllerState?.motionQueued == false

@Composable
internal fun rememberUsbExport(actions: SettingsActions, version: String, dashboard: StateFlow<DashboardState>): () -> Unit {
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) actions.runAction(SettingsAction.USB, version, dashboard) else actions.result(R.string.settings_action_failed)
    }
    return {
        if (StorageSources.requiresPermission) permission.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        else actions.runAction(SettingsAction.USB, version, dashboard)
    }
}

@Composable
internal fun SettingsDialogs(actions: SettingsActions, dashboard: StateFlow<DashboardState>, version: String,
                            developer: Boolean, toggleDeveloper: () -> Unit) {
    val current = actions.dialog ?: return
    val dismiss = { actions.dialog = null }
    val state by dashboard.collectAsStateWithLifecycle()
    val reset = if (current == SettingsAction.RESET && state.idleForMaintenance()) rememberFactoryReset(state) else null
    val busy = current == SettingsAction.CLEAR && !state.idleForMaintenance() ||
        current == SettingsAction.RESET && reset == null
    val title = when (current) {
        SettingsAction.CLEAR -> R.string.settings_action_clear
        SettingsAction.RESET -> R.string.settings_action_reset
        SettingsAction.DEVELOPER -> if (developer) R.string.settings_action_dev_off else R.string.settings_action_dev_on
        else -> null
    }
    StockAlertDialog(onDismissRequest = { if (current != SettingsAction.WORKING) dismiss() },
        title = { title?.let { Text(stringResource(it)) } },
        text = {
            when {
                busy && current == SettingsAction.RESET -> Text(stringResource(R.string.reset_blocked))
                busy -> Text(stringResource(R.string.settings_action_busy))
                current == SettingsAction.WORKING -> LinearProgressIndicator(Modifier.fillMaxWidth())
                current == SettingsAction.RESULT -> Text(stringResource(actions.message, actions.argument))
                current == SettingsAction.CLEAR -> Text(stringResource(R.string.settings_action_clear_help))
                current == SettingsAction.RESET -> Text(stringResource(R.string.reset_warning))
            }
        }, confirmButton = {
            if (!busy) when (current) {
                SettingsAction.DEVELOPER -> StockPrimaryButton({ toggleDeveloper(); dismiss() }) {
                    Text(stringResource(R.string.confirm_adjustment))
                }
                SettingsAction.CLEAR -> StockPrimaryButton({ actions.runAction(current, version, dashboard) }) {
                    Text(stringResource(R.string.settings_action_clear))
                }
                SettingsAction.RESET -> if (reset != null) StockPrimaryButton({ actions.confirmReset(reset) }) {
                    Text(stringResource(R.string.reset_confirm))
                }
                else -> Unit
            }
        }, dismissButton = {
            if (current != SettingsAction.WORKING) StockSecondaryButton(dismiss) {
                Text(stringResource(if (busy || current == SettingsAction.RESULT) R.string.settings_dismiss else R.string.cancel))
            }
        })
}
