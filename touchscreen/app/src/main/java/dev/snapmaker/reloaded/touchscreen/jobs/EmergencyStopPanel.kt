package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.control.EmergencyStopPhase
import dev.snapmaker.reloaded.control.EmergencyStopState
import dev.snapmaker.reloaded.touchscreen.Panel
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.StockCheckRow
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.WorkflowPanelScaffold
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun EmergencyStopPanel(owner: EmergencyStopOwner, connect: (action: () -> Unit) -> Unit,
    back: () -> Unit, openRecovery: () -> Unit, connectionsAllowed: Boolean = true, alarmEnabled: Boolean = true,
    banner: @Composable () -> Unit = {}, fixtures: @Composable (EmergencyStopState) -> Unit = {}) {
    val state by owner.state.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    var confirmClose by rememberSaveable { mutableStateOf(false) }
    var confirmRestart by rememberSaveable { mutableStateOf(false) }
    var resolved by rememberSaveable { mutableStateOf(false) }
    EmergencyStopAlarm(alarmEnabled && state.connected && state.phase == EmergencyStopPhase.OBSERVING && state.pressed == true)
    val available = state.connected && !state.busy
    val canRestart = available && state.phase == EmergencyStopPhase.OBSERVING && state.pressed == false
    LaunchedEffect(hasSession, state.pressed) {
        if (!hasSession || state.pressed != false) { resolved = false; confirmRestart = false }
    }
    if (confirmClose) StockConfirmDialog(stringResource(R.string.emergency_close), stringResource(R.string.emergency_close_help),
        stringResource(R.string.emergency_close), { confirmClose = false; owner.close() }, { confirmClose = false })
    if (confirmRestart) StockConfirmDialog(
        title = stringResource(R.string.stock_continue),
        confirmLabel = stringResource(R.string.stock_continue),
        onConfirm = { confirmRestart = false; resolved = false; owner.restart() },
        onDismiss = { confirmRestart = false; resolved = false },
        confirmEnabled = canRestart && resolved,
        textContent = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.emergency_restart_help))
                StockCheckRow(resolved, R.string.emergency_resolved, canRestart) { resolved = it }
            }
        },
    )
    WorkflowPanelScaffold(
        title = R.string.emergency_title,
        back = back,
        hasSession = hasSession,
        busy = state.busy,
        connectLabel = R.string.emergency_connect,
        closeLabel = R.string.emergency_close,
        connectionsAllowed = connectionsAllowed,
        onConnect = { connect(owner::connect) },
        onClose = { confirmClose = true },
        banner = banner,
    ) {
        Panel(stringResource(R.string.emergency_title)) {
            when (state.phase) {
                EmergencyStopPhase.DISCONNECTED -> Text(stringResource(R.string.emergency_disconnected))
                EmergencyStopPhase.OBSERVING -> {
                    Text(stringResource(when (state.pressed) {
                        true -> R.string.emergency_pressed
                        false -> R.string.emergency_released
                        null -> R.string.emergency_unobserved
                    }))
                    StockPrimaryButton({ resolved = false; confirmRestart = true }, enabled = canRestart) {
                        Text(stringResource(R.string.stock_continue))
                    }
                }
                EmergencyStopPhase.RESTARTING -> Text(stringResource(R.string.emergency_restarting))
                EmergencyStopPhase.RECONNECT_REQUIRED -> {
                    Text(stringResource(R.string.emergency_reconnect_help))
                    if (!LocalManagedConnection.current) StockPrimaryButton({ connect(owner::reconnectAndVerify) }, enabled = !state.busy && connectionsAllowed) {
                        Text(stringResource(R.string.emergency_reconnect))
                    }
                }
                EmergencyStopPhase.COMPLETE -> {
                    Text(stringResource(R.string.emergency_complete))
                    StockPrimaryButton({ owner.close(openRecovery) }, enabled = !state.busy) {
                        Text(stringResource(R.string.emergency_open_recovery))
                    }
                }
                EmergencyStopPhase.UNKNOWN -> Text(stringResource(R.string.emergency_unknown))
            }
            state.controller?.let { Text(stringResource(R.string.emergency_controller, it.rawState)) }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        fixtures(state)
        if (!LocalManagedConnection.current) Text(stringResource(R.string.emergency_close_help))
    }
}
