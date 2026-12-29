package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.XyCalibrationState
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Stable
internal class SimulatedConnectState(
    val connecting: Boolean,
    val error: String?,
    val connect: (() -> Unit) -> Unit,
)

/** Shared coroutine guard and error reporting for simulator panel Connect buttons. */
@Composable
internal fun rememberSimulatedConnect(
    busy: Boolean,
    beforeSimulation: suspend () -> Unit,
    preConnect: () -> Unit = {},
): SimulatedConnectState {
    val scope = rememberCoroutineScope()
    var connecting by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    val currentBusy by rememberUpdatedState(busy)
    val currentBefore by rememberUpdatedState(beforeSimulation)
    val currentPre by rememberUpdatedState(preConnect)
    val connect: (() -> Unit) -> Unit = remember(scope) {
        { action ->
            if (!connecting && !currentBusy) {
                connecting = true
                connectError = null
                scope.launch {
                    try {
                        currentBefore()
                        currentPre()
                        action()
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        connectError = failure.message
                    } finally {
                        connecting = false
                    }
                }
            }
        }
    }
    return SimulatedConnectState(connecting, connectError, connect)
}

@Composable
internal fun SimulatedConnectBanner(
    helpRes: Int,
    connect: SimulatedConnectState,
    errorText: String? = connect.error,
) {
    Text(stringResource(helpRes))
    if (connect.connecting) LinearProgressIndicator(Modifier.fillMaxWidth())
    errorText?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

internal fun simulateXyRefillTemperature(peer: SimulatedJobController, xyState: XyCalibrationState) {
    check(xyState.job.phase == JobPhase.PAUSED)
    val guide = checkNotNull(xyState.filamentRefill)
    peer.simulateNozzleTemperature(guide.nozzle.index, guide.nozzle.targetTemperature)
}

internal fun simulateXyFilament(peer: SimulatedJobController, xyState: XyCalibrationState, present: Boolean) {
    check(xyState.job.phase == JobPhase.PAUSED)
    val guide = checkNotNull(xyState.filamentRefill)
    peer.simulateFilamentPresence(guide.nozzle.index, present)
}
