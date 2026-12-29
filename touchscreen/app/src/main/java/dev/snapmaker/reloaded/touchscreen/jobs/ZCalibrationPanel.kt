@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.control.ZCalibrationPhase
import dev.snapmaker.reloaded.control.ZCalibrationProcedure
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.touchscreen.ControllerFaults
import dev.snapmaker.reloaded.touchscreen.Panel
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.WorkflowPanelScaffold
import dev.snapmaker.reloaded.touchscreen.R

private val Z_STEP_VALUES = listOf(20, 100, 1000, 5000)
private val Z_STEP_DIRECTIONS = listOf(-1, 1)
private val Z_COORDINATE_AXES = listOf(MotionAxis.X, MotionAxis.Y, MotionAxis.Z)

@Composable
fun ZCalibrationPanel(owner: ZCalibrationOwner, connect: (action: () -> Unit) -> Unit, back: () -> Unit, home: () -> Unit,
    connectionsAllowed: Boolean = true, banner: @Composable () -> Unit = {}, initialProcedure: ZCalibrationProcedure = ZCalibrationProcedure.SENSOR) {
    val state by owner.state.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    var step by rememberSaveable { mutableIntStateOf(100) }
    var confirmBegin by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf(false) }
    val procedure = state.procedure ?: initialProcedure
    val terminal = state.phase in setOf(ZCalibrationPhase.ACCEPTED, ZCalibrationPhase.CANCELLED)
    val available = state.connected && !state.busy
    val ready = available && state.phase == ZCalibrationPhase.READY
    val active = available && state.phase in setOf(ZCalibrationPhase.ACTIVE, ZCalibrationPhase.READY_TO_SAVE)
    val manual = state.manualExtruder.takeIf { active }
    if (state.phase == ZCalibrationPhase.ACCEPTED && state.error == null && state.faults?.faults.isNullOrEmpty()) {
        CalibrationCompleted({ owner.close(); back() }, { owner.close(); home() }, zOffset = true) {
            if (!LocalManagedConnection.current) {
                Text(stringResource(R.string.z_calibration_accepted))
                state.rightNozzleOffsets?.firstOrNull { it.axis == MotionAxis.Z.wireValue }?.let {
                    Text(stringResource(R.string.maintenance_axis_position, "Z", it.value.toString()))
                }
                StockSecondaryButton(owner::close, enabled = !state.busy) { Text(stringResource(R.string.calibration_close)) }
            }
        }
        return
    }
    var confirmContact by rememberSaveable(state.completedSteps, state.phase) { mutableStateOf(false) }
    if (confirmContact && manual != null) {
        val left = manual == Extruder.LEFT
        StockConfirmDialog(
            stringResource(if (left) R.string.guide_a400_leveling_z_calibration_manual_save_l
                else R.string.guide_a400_leveling_z_calibration_manual_save_r),
            stringResource(if (left) R.string.guide_a400_leveling_z_calibration_manual_save_l_content
                else R.string.guide_a400_leveling_z_calibration_manual_save_r_content),
            stringResource(R.string.lsr_save),
            {
                confirmContact = false
                if (state.phase == ZCalibrationPhase.READY_TO_SAVE) owner.save() else owner.next()
            },
            { confirmContact = false },
        )
    }
    if (confirmBegin) StockConfirmDialog(
        stringResource(R.string.z_calibration_setup_title),
        stringResource(R.string.stock_start_clean),
        stringResource(R.string.stock_next),
        { confirmBegin = false; owner.begin(procedure) },
        { confirmBegin = false },
        confirmEnabled = ready,
    )
    if (confirmClose) StockConfirmDialog(
        stringResource(R.string.calibration_close_title),
        stringResource(R.string.calibration_close_warning),
        stringResource(R.string.z_calibration_disconnect),
        { confirmClose = false; owner.close() },
        { confirmClose = false },
    )
    WorkflowPanelScaffold(
        title = R.string.z_calibration_title,
        back = back,
        hasSession = hasSession,
        busy = state.busy,
        connectLabel = R.string.z_calibration_connect,
        closeLabel = R.string.calibration_close,
        connectionsAllowed = connectionsAllowed,
        onConnect = { connect(owner::connect) },
        onClose = {
            if (state.busy || state.phase == ZCalibrationPhase.UNKNOWN || state.procedure != null && !terminal) confirmClose = true
            else owner.close()
        },
        banner = banner,
        outerSpacing = 10.dp,
        headerActionsInHeader = true,
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.weight(1f)) { Panel(stringResource(R.string.z_calibration_procedure)) {
                Text(stringResource(when (state.phase) {
                    ZCalibrationPhase.READY -> if (state.connected) R.string.calibration_ready else R.string.calibration_disconnected
                    ZCalibrationPhase.ACTIVE -> R.string.z_calibration_active
                    ZCalibrationPhase.READY_TO_SAVE -> R.string.z_calibration_ready_to_save
                    ZCalibrationPhase.ACCEPTED -> R.string.z_calibration_accepted
                    ZCalibrationPhase.CANCELLED -> R.string.calibration_cancelled
                    ZCalibrationPhase.UNKNOWN -> R.string.calibration_unknown
                }))
                if (state.procedure == null) {
                    StockPrimaryButton(onClick = { confirmBegin = true }, enabled = ready) { Text(stringResource(R.string.stock_next)) }
                    Text(stringResource(when (procedure) {
                        ZCalibrationProcedure.AUTOMATIC -> R.string.stock_controls_z_auto_description
                        ZCalibrationProcedure.MANUAL -> R.string.stock_controls_z_manual_description
                        ZCalibrationProcedure.SENSOR -> R.string.stock_controls_z_sensor_description
                    }))
                } else {
                    Text(stringResource(procedureLabel(procedure)), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.z_calibration_progress, state.completedSteps, procedure.steps))
                    if (!terminal && state.phase != ZCalibrationPhase.UNKNOWN && state.completedSteps > 0) Text(stringResource(when {
                        state.manualExtruder == Extruder.LEFT -> R.string.z_calibration_left_contact
                        state.manualExtruder == Extruder.RIGHT -> R.string.z_calibration_right_contact
                        state.completedSteps == 1 -> R.string.z_calibration_left_probed
                        else -> R.string.z_calibration_right_probed
                    }))
                    if (state.manualExtruder != null && !terminal && state.phase != ZCalibrationPhase.UNKNOWN) {
                        Text(stringResource(if (state.manualExtruder == Extruder.LEFT)
                            R.string.stock_controls_z_left_contact_description else R.string.stock_controls_z_right_contact_description))
                        Text(stringResource(if (state.phase == ZCalibrationPhase.READY_TO_SAVE)
                            R.string.z_calibration_final_contact else R.string.z_calibration_capture_next))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Z_STEP_VALUES.forEach { value ->
                                FilterChip(modifier = Modifier.heightIn(min = 56.dp), selected = step == value, onClick = { step = value }, enabled = manual != null,
                                    label = { Text(stringResource(R.string.z_step, value / 1000.0)) })
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Z_STEP_DIRECTIONS.forEach { direction ->
                                val delta = direction * step
                                StockPrimaryButton(onClick = { owner.adjustZ(FixedPoint(delta)) }, enabled = manual != null) {
                                    Text(stringResource(if (direction < 0) R.string.calibration_z_down else R.string.calibration_z_up))
                                }
                            }
                        }
                    }
                    if (state.phase == ZCalibrationPhase.ACTIVE) StockPrimaryButton({ if (procedure == ZCalibrationProcedure.MANUAL) confirmContact = true else owner.next() }, enabled = active) {
                        Text(stringResource(R.string.stock_next))
                    }
                    if (state.phase == ZCalibrationPhase.READY_TO_SAVE) StockPrimaryButton({ if (procedure == ZCalibrationProcedure.MANUAL) confirmContact = true else owner.save() }, enabled = active) {
                        Text(stringResource(R.string.lsr_save))
                    }
                    if (!terminal) StockSecondaryButton(owner::cancel, enabled = available) {
                        Text(stringResource(R.string.calibration_cancel))
                    }
                    Text(stringResource(if (state.phase == ZCalibrationPhase.ACCEPTED)
                        R.string.z_calibration_acceptance_help else R.string.z_calibration_exit_help))
                }
            } }
            Box(Modifier.weight(1f)) { Panel(stringResource(R.string.maintenance_coordinates)) {
                if (state.phase in setOf(ZCalibrationPhase.ACTIVE, ZCalibrationPhase.READY_TO_SAVE)) {
                    ZCalibrationIllustration(state.manualExtruder, state.completedSteps)
                }
                Z_COORDINATE_AXES.forEach { axis ->
                    val position = state.coordinates?.coordinates?.singleOrNull { it.axis == axis.wireValue }?.value
                    Text(stringResource(R.string.maintenance_axis_position, axis.name, position?.toString() ?: "—"))
                }
                state.fdm?.extruders?.singleOrNull { it.activeStatus == 1 }?.let { nozzle ->
                    Text(stringResource(if (nozzle.index == 0) R.string.stock_nozzle_l else R.string.stock_nozzle_r))
                }
                state.rightNozzleOffsets?.let { offsets ->
                    Text(stringResource(R.string.z_calibration_offsets), style = MaterialTheme.typography.titleMedium)
                    offsets.forEach { axis ->
                        Text(stringResource(R.string.maintenance_axis_position,
                            MotionAxis.entries.single { it.wireValue == axis.axis }.name, axis.value.toString()))
                    }
                }
                ControllerFaults(state.faults)
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } }
        }
    }
}

private fun procedureLabel(procedure: ZCalibrationProcedure): Int = when (procedure) {
    ZCalibrationProcedure.AUTOMATIC -> R.string.z_calibration_automatic
    ZCalibrationProcedure.MANUAL -> R.string.z_calibration_manual
    ZCalibrationProcedure.SENSOR -> R.string.z_calibration_sensor
}


@Composable
internal fun ZCalibrationIllustration(contact: Extruder?, completedSteps: Int) {
    val image = when (contact) {
        Extruder.LEFT -> R.drawable.pic_z_offset_calibration_double_extruder_manual_mode_calibration_left_nozzle
        Extruder.RIGHT -> R.drawable.pic_z_offset_calibration_double_extruder_manual_mode_calibration_right_nozzle
        null -> if (completedSteps < 2) R.drawable.pic_leveling_z_left else R.drawable.pic_leveling_z_right
    }
    Image(painterResource(image), null, Modifier.fillMaxWidth().height(if (contact == null) 112.dp else 359.dp))
}
