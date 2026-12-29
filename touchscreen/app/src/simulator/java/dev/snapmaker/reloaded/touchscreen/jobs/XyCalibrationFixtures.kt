package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.job.FilamentRefillStep
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.XyCalibrationPhase
import dev.snapmaker.reloaded.job.XyCalibrationState
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun XyCalibrationFixtures(state: XyCalibrationState, simulateTargets: () -> Unit,
    stepPrint: () -> Unit, finishPrint: () -> Unit, simulateRefillTemperature: () -> Unit,
    simulateFilamentPresence: (Boolean) -> Unit, enabled: Boolean = true) {
    val available = enabled && state.connected && !state.busy
    if (state.phase == XyCalibrationPhase.HEATING)
        OutlinedButton(simulateTargets, enabled = available) { Text(stringResource(R.string.xy_heat_fixture)) }
    if (state.phase in setOf(XyCalibrationPhase.PRINTING, XyCalibrationPhase.VERIFYING) &&
        state.job.phase == JobPhase.WORKING) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(stepPrint, enabled = available) { Text(stringResource(R.string.xy_step)) }
        OutlinedButton(finishPrint, enabled = available) { Text(stringResource(R.string.xy_complete_fixture)) }
    }
    if (state.phase in setOf(XyCalibrationPhase.PRINTING, XyCalibrationPhase.VERIFYING) &&
        state.job.phase == JobPhase.PAUSED) state.filamentRefill?.let { guide ->
        OutlinedButton(simulateRefillTemperature, enabled = available && guide.nozzle.targetTemperature > 0) {
            Text(stringResource(R.string.simulate_active_nozzle_at_target))
        }
        if (guide.step == FilamentRefillStep.REMOVE)
            OutlinedButton({ simulateFilamentPresence(false) }, enabled = available) {
                Text(stringResource(R.string.simulate_filament_removed))
            }
        if (guide.step == FilamentRefillStep.INSERT)
            OutlinedButton({ simulateFilamentPresence(true) }, enabled = available) {
                Text(stringResource(R.string.fdm_setup_filament_fixture))
            }
        Text(stringResource(R.string.filament_sensor_simulation_help))
    }
}
