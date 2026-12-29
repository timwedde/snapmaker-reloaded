package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.control.AutoBedCalibrationPhase
import dev.snapmaker.reloaded.job.FdmSetupSession
import dev.snapmaker.reloaded.job.FdmSetupStage
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun FdmSetupFixtures(core: FdmSetupSession, simulation: FdmSetupSimulation, owner: FdmSetupOwner,
    available: Boolean, uncertain: Boolean) {
    val setup by core.state.collectAsStateWithLifecycle()
    when (setup.stage) {
        FdmSetupStage.LOADING -> {
            val state by core.loading.state.collectAsStateWithLifecycle()
            if (state.selected != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ simulation.simulateTargets(owner) }, enabled = available && !uncertain && !state.busy && state.connected) {
                    Text(stringResource(R.string.xy_heat_fixture))
                }
                Button({ simulation.simulateFilamentPresent(owner) }, enabled = available && !uncertain && !state.busy && state.connected) {
                    Text(stringResource(R.string.fdm_setup_filament_fixture))
                }
            }
        }
        FdmSetupStage.BED -> {
            val state by core.bed.state.collectAsStateWithLifecycle()
            if (state.phase == AutoBedCalibrationPhase.PREPARED)
                Button({ simulation.simulateTargets(owner) }, enabled = available && !uncertain && !state.busy && state.connected) {
                    Text(stringResource(R.string.xy_heat_fixture))
                }
            if (state.phase in setOf(AutoBedCalibrationPhase.PROBING, AutoBedCalibrationPhase.ABORTING, AutoBedCalibrationPhase.UNKNOWN))
                Button({ simulation.advanceProbe(owner) }, enabled = state.connected) {
                    Text(stringResource(if (state.phase == AutoBedCalibrationPhase.ABORTING)
                        R.string.auto_calibration_complete_abort else R.string.auto_calibration_advance))
                }
        }
        FdmSetupStage.XY -> {
            val state by core.xy.state.collectAsStateWithLifecycle()
            XyCalibrationFixtures(state, { simulation.simulateTargets(owner) }, { simulation.stepPrint(owner) },
                { simulation.finishSimulatedPrint(owner) }, { simulation.simulateRefillTemperature(owner) },
                { simulation.simulateXyFilamentPresence(owner, it) }, enabled = available && !uncertain)
        }
        else -> Unit
    }
}
