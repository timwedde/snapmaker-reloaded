package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.control.HotendReplacementPhase
import dev.snapmaker.reloaded.control.HotendReplacementState
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.touchscreen.Panel
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun HotendReplacementFixtures(state: HotendReplacementState, simulation: HotendReplacementSimulation,
    owner: HotendReplacementOwner) {
    val nextHotendIds by simulation.nextHotendIds.collectAsStateWithLifecycle()
    val available = state.connected && !state.busy
    if (state.phase in setOf(HotendReplacementPhase.HEATING, HotendReplacementPhase.COOLING, HotendReplacementPhase.REPLACE_HOTEND))
        Panel(stringResource(R.string.hotend_fixture)) {
            when (state.phase) {
                HotendReplacementPhase.HEATING -> OutlinedButton({ simulation.simulateHeated(owner) }, enabled = available) {
                    Text(stringResource(R.string.hotend_fixture_heat))
                }
                HotendReplacementPhase.COOLING -> OutlinedButton({ simulation.simulateCooled(owner) }, enabled = available) {
                    Text(stringResource(R.string.hotend_fixture_cool))
                }
                HotendReplacementPhase.REPLACE_HOTEND -> {
                    Text(stringResource(R.string.hotend_fixture_boot_help))
                    for (extruder in Extruder.entries) {
                        Text(stringResource(R.string.hotend_fixture_nozzle,
                            stringResource(if (extruder == Extruder.LEFT) R.string.hotend_left else R.string.hotend_right)))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(4 to "0.2", 0 to "0.4", 1 to "0.6", 2 to "0.8").forEach { (id, diameter) ->
                                FilterChip(selected = nextHotendIds[extruder.wireValue] == id,
                                    onClick = { simulation.selectNextHotend(owner, extruder, id) }, enabled = available,
                                    label = { Text(stringResource(R.string.hotend_diameter, diameter)) })
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
}
