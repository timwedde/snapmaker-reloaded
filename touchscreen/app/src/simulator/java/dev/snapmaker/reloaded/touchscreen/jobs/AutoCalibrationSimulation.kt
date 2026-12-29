package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.control.AutoBedCalibrationPhase
import dev.snapmaker.reloaded.control.AutoBedCalibrationState
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Explicit synthetic thermal and probe fixtures, separate from the shared calibration owner. */
class AutoCalibrationSimulation(private val scope: CoroutineScope) {
    private var peer: SimulatedJobController? = null
    private val mutableRevision = MutableStateFlow(0)
    val revision = mutableRevision.asStateFlow()

    fun createTransport(): ByteTransport = SimulatedJobController(subscriptionScope = scope).also {
        it.simulateHomed(false)
        peer = it
        mutableRevision.value++
    }

    fun nativeState() = peer?.autoBedCalibrationState()

    fun simulateTargetTemperatures(state: AutoBedCalibrationState) {
        val controller = checkNotNull(peer) { "Connect automatic calibration first" }
        val target = checkNotNull(state.requestedBedTemperature) { "Prepare calibration first" }
        check(state.connected && !state.busy && state.phase == AutoBedCalibrationPhase.PREPARED && target > 0)
        controller.simulateNozzleTemperature(0, 150.0)
        controller.simulateBedTemperature(0, target.toDouble())
        controller.simulateBedTemperature(1, target.toDouble())
        mutableRevision.value++
    }

    fun advanceProbePoint(state: AutoBedCalibrationState) = advanceProbe(state, 20.0)
    fun simulateFailedProbe(state: AutoBedCalibrationState) = advanceProbe(state, Double.NaN)

    private fun advanceProbe(state: AutoBedCalibrationState, sample: Double) {
        val controller = peer ?: return
        val native = controller.autoBedCalibrationState()
        if (!state.connected || !native.running || state.busy && !native.abortRequested ||
            state.phase !in setOf(AutoBedCalibrationPhase.PROBING, AutoBedCalibrationPhase.ABORTING, AutoBedCalibrationPhase.UNKNOWN)) return
        controller.advanceAutoBedProbe(sample)
        mutableRevision.value++
    }
}

@Composable
fun SimulatedAutomaticCalibrationPanel(owner: AutoCalibrationOwner, simulation: AutoCalibrationSimulation,
    beforeSimulation: suspend () -> Unit, home: () -> Unit, initialGrid: Int = 5, initialBedTemperature: Int = 70, back: () -> Unit) {
    val state by owner.state.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    val revision by simulation.revision.collectAsStateWithLifecycle()
    val native = remember(state, hasSession, revision) { simulation.nativeState().takeIf { hasSession } }
    val sim = rememberSimulatedConnect(state.busy, beforeSimulation)
    val canStep = state.connected && native?.running == true && (!state.busy || native.abortRequested) &&
        state.phase in setOf(AutoBedCalibrationPhase.PROBING, AutoBedCalibrationPhase.ABORTING, AutoBedCalibrationPhase.UNKNOWN)
    AutomaticCalibrationPanel(owner, connect = sim.connect, back = back, home = home,
        connectionsAllowed = !sim.connecting, initialGrid = initialGrid, initialBedTemperature = initialBedTemperature,
        banner = { SimulatedConnectBanner(R.string.auto_calibration_simulation_help, sim) },
        temperatureFixture = {
        OutlinedButton(onClick = { simulation.simulateTargetTemperatures(state); owner.refresh() },
            enabled = state.connected && !state.busy) {
            Text(stringResource(R.string.auto_calibration_simulate_temperatures))
        }
    }, probeFixture = {
        Text(stringResource(R.string.auto_calibration_probe_help))
        OutlinedButton(onClick = { simulation.advanceProbePoint(state) }, enabled = canStep) {
            Text(stringResource(if (native?.abortRequested == true) R.string.auto_calibration_complete_abort
                else R.string.auto_calibration_advance))
        }
        OutlinedButton(onClick = { simulation.simulateFailedProbe(state) },
            enabled = canStep && !state.busy && !native.abortRequested) {
            Text(stringResource(R.string.auto_calibration_fail_probe))
        }
    })
}
