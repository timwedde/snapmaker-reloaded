package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.CoroutineScope

/** Declared synthetic unhomed initial state, never physical calibration evidence. */
class ManualCalibrationSimulation(private val scope: CoroutineScope) {
    fun createTransport(): ByteTransport = SimulatedJobController(subscriptionScope = scope).also {
        it.simulateHomed(false)
    }
}

@Composable
fun SimulatedManualCalibrationPanel(owner: ManualCalibrationOwner, beforeSimulation: suspend () -> Unit, home: () -> Unit, initialGrid: Int = 5, back: () -> Unit) {
    val state by owner.state.collectAsStateWithLifecycle()
    val sim = rememberSimulatedConnect(state.busy, beforeSimulation)
    ManualCalibrationPanel(owner, connect = sim.connect, back = back, home = home,
        connectionsAllowed = !sim.connecting, initialGrid = initialGrid,
        banner = { SimulatedConnectBanner(R.string.calibration_simulation_help, sim) })
}
