package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.control.EmergencyStopPhase
import dev.snapmaker.reloaded.control.EmergencyStopState
import dev.snapmaker.reloaded.touchscreen.Panel
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun EmergencyStopFixtures(state: EmergencyStopState, simulation: EmergencyStopSimulation, owner: EmergencyStopOwner) {
    if (state.phase == EmergencyStopPhase.OBSERVING) Panel(stringResource(R.string.emergency_fixture)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ simulation.setPressed(owner, false) }, enabled = state.connected && !state.busy && state.pressed == true) {
                    Text(stringResource(R.string.emergency_fixture_release))
                }
                OutlinedButton({ simulation.setPressed(owner, true) }, enabled = state.connected && !state.busy && state.pressed == false) {
                    Text(stringResource(R.string.emergency_fixture_press))
                }
            }
            Text(stringResource(R.string.emergency_fixture_help))
        }
    }
}
