package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.simulator.JobScenario
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.CoroutineScope

/** Explicit fixture input; no thermal model, automatic heating or connection. */
class MaintenanceSimulation(private val scope: CoroutineScope) {
    private var withAccessories = false
    private var peer: SimulatedJobController? = null

    fun createTransport(): ByteTransport = SimulatedJobController(
        scenario = if (withAccessories) JobScenario.FDM_WITH_ACCESSORIES else JobScenario.NORMAL,
        subscriptionScope = scope,
    ).also {
        it.simulateHomed(false)
        peer = it
    }

    fun configureConnection(withAccessories: Boolean) {
        this.withAccessories = withAccessories
    }

    fun simulateTargetTemperature(owner: MaintenanceOwner) = owner.runFixture { state ->
        val nozzle = checkNotNull(state.fdm).extruders.single { it.activeStatus == 1 }
        checkNotNull(peer).simulateNozzleTemperature(nozzle.index, nozzle.targetTemperature)
    }

    fun simulateBedTargetTemperatures(owner: MaintenanceOwner) = owner.runFixture { state ->
        val bed = checkNotNull(state.bed) { "Heated bed unavailable" }
        bed.zones.forEach { checkNotNull(peer).simulateBedTemperature(it.index, it.targetTemperature.toDouble()) }
    }
}

@Composable
fun SimulatedMaintenancePanel(owner: MaintenanceOwner, simulation: MaintenanceSimulation,
    beforeSimulation: suspend () -> Unit, connectionsAllowed: Boolean = true, openDryer: (() -> Unit)? = null, back: () -> Unit) {
    val state by owner.state.collectAsStateWithLifecycle()
    var withAccessories by rememberSaveable { mutableStateOf(false) }
    val sim = rememberSimulatedConnect(state.busy, beforeSimulation) { simulation.configureConnection(withAccessories) }
    val accessoryFixtureLabel = stringResource(R.string.maintenance_accessory_fixture)
    MaintenancePanel(owner, connect = sim.connect, back = back,
        connectionsAllowed = connectionsAllowed && !sim.connecting, initialTab = 2, openDryer = openDryer,
        banner = { Text(stringResource(R.string.maintenance_simulated_help)) },
        connectionOptions = {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Checkbox(checked = withAccessories, onCheckedChange = { withAccessories = it },
                    enabled = !state.busy && !sim.connecting,
                    modifier = Modifier.semantics { contentDescription = accessoryFixtureLabel })
                Text(accessoryFixtureLabel)
            }
        }, nozzleTemperatureFixture = { enabled ->
            OutlinedButton(onClick = { simulation.simulateTargetTemperature(owner) }, enabled = enabled) {
                Text(stringResource(R.string.maintenance_simulate_temperature))
            }
        }, bedTemperatureFixture = { enabled ->
            OutlinedButton(onClick = { simulation.simulateBedTargetTemperatures(owner) }, enabled = enabled) {
                Text(stringResource(R.string.maintenance_bed_simulate))
            }
        })
}
