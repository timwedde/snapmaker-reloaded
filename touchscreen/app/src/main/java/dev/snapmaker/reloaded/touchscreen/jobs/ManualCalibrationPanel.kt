package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.control.ManualBedCalibrationPhase
import dev.snapmaker.reloaded.controller.BedCalibrationGrid
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.touchscreen.ControllerFaults
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.R

private val MANUAL_STEP_VALUES = listOf(20, 100, 1000, 5000)
private val MANUAL_STEP_DIRECTIONS = listOf(1, -1)

@Composable
fun ManualCalibrationPanel(owner: ManualCalibrationOwner, connect: (action: () -> Unit) -> Unit, back: () -> Unit, home: () -> Unit,
    connectionsAllowed: Boolean = true, banner: @Composable () -> Unit = {}, initialGrid: Int = 5) {
    val state by owner.state.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    val grid = initialGrid
    var step by rememberSaveable { mutableIntStateOf(100) }
    var confirmClose by remember { mutableStateOf(false) }
    val active = state.connected && state.phase == ManualBedCalibrationPhase.ACTIVE && !state.busy
    val ready = state.connected && state.phase == ManualBedCalibrationPhase.READY && !state.busy
    val selectedGrid = state.grid ?: grid
    val route = remember(selectedGrid) { BedCalibrationGrid(selectedGrid) }
    val uncertain = state.phase == ManualBedCalibrationPhase.UNKNOWN
    if (ready) BedPreparationDialog(state.error, { owner.close(); back() }) { owner.begin(grid) }
    if (state.phase == ManualBedCalibrationPhase.FAILED) CalibrationFailure()
    if (confirmClose) StockConfirmDialog(
        stringResource(R.string.calibration_close_title),
        stringResource(R.string.calibration_close_warning),
        stringResource(R.string.calibration_close),
        { confirmClose = false; owner.close() },
        { confirmClose = false },
    )
    if (state.phase == ManualBedCalibrationPhase.SAVED) {
        CalibrationCompleted({ owner.close(); back() }, { owner.close(); home() })
        return
    }
    Column(Modifier.fillMaxSize()) {
        CalibrationHeader(stringResource(R.string.calibration_title),
            stringResource(R.string.calibration_progress, state.ordinal, route.totalPoints), back)
        banner()
        ControllerFaults(state.faults)
        if (!LocalManagedConnection.current) {
            if (!hasSession) StockPrimaryButton({ connect(owner::connect) }, enabled = !state.busy && connectionsAllowed) {
                Text(stringResource(R.string.calibration_connect))
            } else StockSecondaryButton({
                if (state.busy || state.phase == ManualBedCalibrationPhase.ACTIVE || uncertain) confirmClose = true else owner.close()
            }) { Text(stringResource(R.string.calibration_close)) }
        }
        Row(Modifier.weight(1f).fillMaxWidth().then(if (LocalManagedConnection.current) Modifier
            else Modifier.verticalScroll(rememberScrollState()).heightIn(min = 668.dp))) {
            Column(Modifier.weight(1f).padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp)) {
                val visited = remember(route, state.ordinal) {
                    route.pointsInOrder.take((state.ordinal - 1).coerceAtLeast(0)).toSet()
                }
                CalibrationGrid(route, visited, state.currentPoint)
                if (state.phase in setOf(ManualBedCalibrationPhase.UNKNOWN, ManualBedCalibrationPhase.FAILED, ManualBedCalibrationPhase.CANCELLED))
                    Text(stringResource(when (state.phase) {
                        ManualBedCalibrationPhase.FAILED -> R.string.calibration_failed
                        ManualBedCalibrationPhase.CANCELLED -> R.string.calibration_cancelled
                        else -> R.string.calibration_unknown
                    }))
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (state.connected && state.phase in setOf(ManualBedCalibrationPhase.ACTIVE, ManualBedCalibrationPhase.UNKNOWN))
                    StockSecondaryButton(owner::cancel, enabled = !state.busy) { Text(stringResource(R.string.calibration_cancel)) }
            }
            Column(Modifier.width(705.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surface).padding(48.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.guide_calibration_intro_manual_leveling_calibrate_the_bed_desc),
                    Modifier.padding(bottom = 16.dp), style = MaterialTheme.typography.bodyMedium)
                Column(Modifier.fillMaxWidth().height(338.dp).background(MaterialTheme.colorScheme.background),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth()) {
                        MANUAL_STEP_VALUES.forEach { value ->
                            Surface(onClick = { step = value }, enabled = active, modifier = Modifier.weight(1f).height(65.dp)
                                .semantics { selected = step == value },
                                color = if (step == value) Color(0xFF2E2E2E) else MaterialTheme.colorScheme.background) {
                                Box(contentAlignment = Alignment.Center) { Text(stringResource(R.string.z_step, value / 1000.0)) }
                            }
                        }
                    }
                    Row(Modifier.weight(1f).width(311.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        for (direction in MANUAL_STEP_DIRECTIONS) {
                            IconButton({ owner.adjustZ(FixedPoint(direction * step)) }, Modifier.size(108.dp), enabled = active) {
                                Image(painterResource(when {
                                    direction > 0 && active -> R.drawable.stock_control_btn_control_up_normal_88x88
                                    direction > 0 -> R.drawable.stock_control_btn_control_up_disabled_88x88
                                    active -> R.drawable.stock_control_btn_control_down_normal_88x88
                                    else -> R.drawable.stock_control_btn_control_down_disabled_88x88
                                }), stringResource(if (direction < 0) R.string.calibration_z_down else R.string.calibration_z_up), Modifier.size(108.dp))
                            }
                            if (direction > 0) Text("Z", style = MaterialTheme.typography.headlineMedium)
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                HorizontalDivider()
                Spacer(Modifier.height(36.dp))
                StockPrimaryButton(if (state.ordinal < route.totalPoints) owner::nextPoint else owner::save,
                    Modifier.align(Alignment.End).size(230.dp, 92.dp), enabled = active && state.ordinal > 0) {
                    Text(stringResource(if (state.ordinal < route.totalPoints) R.string.calibration_next else R.string.lsr_save))
                }
            }
        }
    }
}
