package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.CoroutineScope

/** Declared synthetic probe returns, never physical measurement or contact evidence. */
class ZCalibrationSimulation(private val scope: CoroutineScope) {
    fun createTransport(): ByteTransport = SimulatedJobController(subscriptionScope = scope).also {
        it.simulateHomed(false)
        it.simulateZProbeReturn(0, 20.0)
        it.simulateZProbeReturn(1, 21.5)
    }
}

@Composable
fun SimulatedZCalibrationPanel(owner: ZCalibrationOwner, beforeSimulation: suspend () -> Unit, home: () -> Unit, initialProcedure: dev.snapmaker.reloaded.control.ZCalibrationProcedure = dev.snapmaker.reloaded.control.ZCalibrationProcedure.SENSOR, back: () -> Unit) {
    val state by owner.state.collectAsStateWithLifecycle()
    val sim = rememberSimulatedConnect(state.busy, beforeSimulation)
    ZCalibrationPanel(owner, connect = sim.connect, back = back, home = home,
        initialProcedure = initialProcedure, connectionsAllowed = !sim.connecting,
        banner = { SimulatedConnectBanner(R.string.z_calibration_simulation_help, sim) })
}
