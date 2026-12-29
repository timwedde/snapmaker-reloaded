package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.touchscreen.Panel
import dev.snapmaker.reloaded.touchscreen.R

import dev.snapmaker.reloaded.control.DryerState
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.DryerReadings
import dev.snapmaker.reloaded.simulator.SimulatedDryerState
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Explicit fixture input; no thermal model, automatic heating or connection. */
class DryerSimulation(private val scope: CoroutineScope) {
    private var peer: SimulatedJobController? = null
    private val mutableFixture = MutableStateFlow<SimulatedDryerState?>(null)
    val fixtureState = mutableFixture.asStateFlow()

    fun createTransport(): ByteTransport {
        // Declared feedback values, not native boot defaults or a thermal model.
        val fixture = SimulatedDryerState(DryerReadings(0, 25, 25, 25, 45, 0, 1800, 1800, 3600, 1, 1))
        val machine = SimulatedJobController(subscriptionScope = scope, dryer = fixture)
        peer = machine
        mutableFixture.value = machine.dryerState()
        return object : ByteTransport by machine {
            override fun close() {
                machine.close()
                if (peer === machine) {
                    peer = null
                    mutableFixture.value = null
                }
            }
        }
    }

    fun simulateRequestedHeating(owner: DryerOwner) = fixture(owner) { state ->
        val requested = checkNotNull(state.requestedHeating) { "No heating request is pending" }
        simulateDryerFeedback(checkNotNull(dryerState()).readings.copy(heating = if (requested) 1 else 0))
    }
    fun simulatePower(owner: DryerOwner, available: Boolean) = fixture(owner) {
        simulateDryerFeedback(checkNotNull(dryerState()).readings.copy(heaterPower = if (available) 1 else 0))
    }
    fun simulateCover(owner: DryerOwner, open: Boolean) = fixture(owner) {
        simulateDryerFeedback(checkNotNull(dryerState()).readings.copy(cover = if (open) 0 else 1))
    }
    fun simulateOnline(owner: DryerOwner, online: Boolean) = fixture(owner) { simulateDryerModuleStatus(if (online) 2 else 5) }
    fun simulateNoRemainingTime(owner: DryerOwner) = fixture(owner) {
        // Remaining time alone cannot establish a stopped module.
        simulateDryerFeedback(checkNotNull(dryerState()).readings.copy(remainingSeconds = 0))
    }
    private fun fixture(owner: DryerOwner, mutate: SimulatedJobController.(DryerState) -> Unit) = owner.runFixture { state ->
        val machine = checkNotNull(peer)
        machine.mutate(state)
        mutableFixture.value = machine.dryerState()
    }
}

@Composable
fun SimulatedDryerPanel(owner: DryerOwner, simulation: DryerSimulation,
    beforeSimulation: suspend () -> Unit, back: () -> Unit) {
    val state by owner.state.collectAsStateWithLifecycle()
    val fixture by simulation.fixtureState.collectAsStateWithLifecycle()
    val sim = rememberSimulatedConnect(state.busy, beforeSimulation)
    DryerPanel(owner, connect = sim.connect, back = back, connectionsAllowed = !sim.connecting, banner = {
        SimulatedConnectBanner(R.string.dryer_simulated_help, sim, sim.error?.let { stringResource(R.string.dryer_last_issue, it) })
    }, fixtures = { enabled ->
        Panel(stringResource(R.string.dryer_fixtures)) {
            Text(stringResource(R.string.dryer_fixture_help))
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                DryerFixtureSwitch(R.string.dryer_fixture_power, fixture?.readings?.heaterPower == 1, enabled, { simulation.simulatePower(owner, it) })
                DryerFixtureSwitch(R.string.dryer_fixture_cover, fixture?.readings?.cover == 0, enabled, { simulation.simulateCover(owner, it) })
                DryerFixtureSwitch(R.string.dryer_fixture_online, fixture?.moduleStatus == 2, enabled, { simulation.simulateOnline(owner, it) })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton({ simulation.simulateRequestedHeating(owner) }, enabled = enabled && state.requestedHeating != null) {
                    Text(stringResource(R.string.dryer_fixture_heating))
                }
                OutlinedButton({ simulation.simulateNoRemainingTime(owner) }, enabled = enabled) { Text(stringResource(R.string.dryer_fixture_remaining)) }
            }
        }
    })
}

@Composable
private fun DryerFixtureSwitch(label: Int, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    val description = stringResource(label)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Switch(checked, change, enabled = enabled, modifier = Modifier.semantics { contentDescription = description })
        Text(description, Modifier.padding(top = 12.dp))
    }
}
