@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.touchscreen.ControllerFaults
import dev.snapmaker.reloaded.touchscreen.Panel
import dev.snapmaker.reloaded.touchscreen.XyCalibrationMaterial
import dev.snapmaker.reloaded.touchscreen.StockCheckRow
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.R

/** Actions are dispatched by the service owner; this UI only retains operator drafts. */
interface XyCalibrationActions {
    fun prepare(targets: XyHeatingTargets, cleanupConfirmed: Boolean, nozzlesConfirmed: Boolean, bedConfirmed: Boolean)
    fun startCalibrationPrint()
    fun setNozzleTemperature(extruder: Extruder, target: Int)
    fun setBedTemperature(target: Int)
    fun prepareFilament()
    fun loadFilament(extruder: Extruder)
    fun pausePrint()
    fun resumePrint()
    fun stopPrint()
    fun reviewCalibrationPrint()
    fun selectCorrection(x: Int, y: Int)
    fun applyCorrection()
    fun exitCalibration()
    fun startVerification()
    fun reviewVerification()
    fun finish()
    fun cancel()
}

private enum class XyDialog { PREPARE, VERIFY, RETRY, CANCEL, STOP }

@Composable
fun XyCalibrationWorkflow(state: XyCalibrationState, actions: XyCalibrationActions,
    enabled: Boolean, sessionOpen: Boolean, uncertain: Boolean = false,
    recalibrate: (() -> Unit)? = null, initialMaterial: XyCalibrationMaterial = XyCalibrationMaterial.PLA, initialTargets: XyHeatingTargets = XyHeatingTargets.PLA) {
    var confirmation by rememberSaveable { mutableStateOf<XyDialog?>(null) }
    var cleanupConfirmed by rememberSaveable { mutableStateOf(false) }
    var nozzlesConfirmed by rememberSaveable { mutableStateOf(false) }
    var bedConfirmed by rememberSaveable { mutableStateOf(false) }
    var visualChecked by rememberSaveable { mutableStateOf(false) }
    val available = enabled && state.connected && !state.busy
    val normal = available && !uncertain
    val ready = normal && state.phase == XyCalibrationPhase.READY
    val targets = initialTargets
    val printing = state.phase in setOf(XyCalibrationPhase.PRINTING, XyCalibrationPhase.VERIFYING)
    val cancellable = available && state.phase !in setOf(XyCalibrationPhase.CANCELLED, XyCalibrationPhase.FINISHED) &&
        state.job.phase in setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.STOPPED, JobPhase.COMPLETED)
    LaunchedEffect(sessionOpen) {
        if (!sessionOpen) { cleanupConfirmed = false; nozzlesConfirmed = false; bedConfirmed = false; visualChecked = false; confirmation = null }
    }
    confirmation?.let { kind ->
        val label = stringResource(when (kind) {
            XyDialog.PREPARE -> R.string.xy_prepare
            XyDialog.VERIFY -> R.string.xy_verify
            XyDialog.RETRY -> R.string.guide_xy_recalibrate
            XyDialog.CANCEL -> R.string.calibration_cancel
            XyDialog.STOP -> R.string.xy_stop
        })
        StockConfirmDialog(
            title = label,
            confirmLabel = label,
            onConfirm = {
                confirmation = null
                when (kind) {
                    XyDialog.PREPARE -> actions.prepare(targets, cleanupConfirmed, nozzlesConfirmed, bedConfirmed)
                    XyDialog.VERIFY -> { visualChecked = false; actions.startVerification() }
                    XyDialog.RETRY -> recalibrate?.invoke()
                    XyDialog.CANCEL -> actions.cancel()
                    XyDialog.STOP -> actions.stopPrint()
                }
            },
            onDismiss = { confirmation = null },
            confirmEnabled = when (kind) {
                XyDialog.PREPARE -> ready && cleanupConfirmed && nozzlesConfirmed && bedConfirmed
                XyDialog.VERIFY -> normal && state.phase == XyCalibrationPhase.EXITED
                XyDialog.RETRY -> normal && state.phase == XyCalibrationPhase.CHECK_RESULT
                XyDialog.CANCEL, XyDialog.STOP -> available
            },
            textContent = {
                Column {
                    Text(stringResource(when (kind) {
                        XyDialog.PREPARE -> R.string.xy_prepare_help
                        XyDialog.VERIFY -> R.string.xy_verify_help
                        XyDialog.RETRY -> R.string.guide_xy_retry_message
                        XyDialog.CANCEL -> R.string.xy_cancel_help
                        XyDialog.STOP -> R.string.xy_stop_help
                    }))
                    if (kind == XyDialog.PREPARE) {
                        StockCheckRow(cleanupConfirmed, R.string.xy_cleanup) { cleanupConfirmed = it }
                        StockCheckRow(nozzlesConfirmed, R.string.xy_nozzles) { nozzlesConfirmed = it }
                        StockCheckRow(bedConfirmed, R.string.xy_bed) { bedConfirmed = it }
                    }
                }
            },
        )
    }

    if (state.phase == XyCalibrationPhase.ADJUSTING) {
        XyCorrectionRuler(state, normal, actions)
        ControllerFaults(state.faults)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (cancellable) StockSecondaryButton({ confirmation = XyDialog.CANCEL }) { Text(stringResource(R.string.calibration_cancel)) }
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.weight(1f)) { Panel(stringResource(R.string.xy_title)) {
            Text(stringResource(R.string.xy_stage, stringResource(when (state.phase) {
                XyCalibrationPhase.READY -> R.string.calibration_ready
                XyCalibrationPhase.HEATING -> R.string.guide_xy_heating
                XyCalibrationPhase.PRINTING -> if (state.fdm?.extruders?.all { it.nozzleDiameter == 0.4 } == true)
                    R.string.guide_calibration_a400_leveling_xy_print_models_content else R.string.controller_mode_xy_calibration_printing
                XyCalibrationPhase.ADJUSTING -> R.string.xy_title
                XyCalibrationPhase.APPLIED -> R.string.xy_accepted
                XyCalibrationPhase.EXITED -> R.string.guide_calibration_a400_leveling_xy_prepare_check_sub_title
                XyCalibrationPhase.VERIFYING -> R.string.guide_calibration_a400_leveling_xy_print_check_mode
                XyCalibrationPhase.CHECK_RESULT -> R.string.guide_xy_check_result
                XyCalibrationPhase.FINISHED -> R.string.guide_xy_finished
                XyCalibrationPhase.CANCELLED -> R.string.calibration_cancelled
                XyCalibrationPhase.UNKNOWN -> R.string.calibration_unknown
            })))
            if (state.phase == XyCalibrationPhase.READY) {
                Text(if (initialMaterial == XyCalibrationMaterial.CUSTOM) stringResource(R.string.nozzle_settings_custom) else initialMaterial.name)
                Text("${targets.left} / ${targets.right} / ${targets.bed} °C")
                StockPrimaryButton(onClick = { confirmation = XyDialog.PREPARE }, enabled = ready) { Text(stringResource(R.string.xy_prepare)) }
            }
            if (state.phase == XyCalibrationPhase.HEATING) {
                StockPrimaryButton(actions::startCalibrationPrint, enabled = normal && state.temperaturesReady) { Text(stringResource(R.string.xy_start)) }
            }
            if (printing || state.phase == XyCalibrationPhase.UNKNOWN) {
                Text(stringResource(R.string.xy_job_report, stringResource(when (state.job.phase) {
                    JobPhase.EMPTY -> R.string.controller_mode_idle
                    JobPhase.READY -> R.string.calibration_ready
                    JobPhase.STARTING -> R.string.controller_mode_starting
                    JobPhase.RECOVERING -> R.string.controller_mode_recovering
                    JobPhase.WORKING -> R.string.controller_mode_printing
                    JobPhase.PAUSING -> R.string.controller_mode_pausing
                    JobPhase.PAUSED -> R.string.controller_mode_paused
                    JobPhase.RESUMING -> R.string.controller_mode_resuming
                    JobPhase.STOPPING -> R.string.controller_mode_stopping
                    JobPhase.STOPPED -> R.string.cnc_off
                    JobPhase.COMPLETED -> R.string.controller_mode_completed
                    JobPhase.FAILED -> R.string.guide_xy_failed
                    JobPhase.UNKNOWN -> R.string.machine_information_unknown
                }), state.job.servedThroughLine?.toString() ?: "—"))
                if (printing && state.job.phase == JobPhase.WORKING) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StockSecondaryButton(actions::pausePrint, enabled = normal) { Text(stringResource(R.string.xy_pause)) }
                    }
                }
                if (printing && state.job.phase == JobPhase.PAUSED) StockPrimaryButton(actions::resumePrint, enabled = normal) { Text(stringResource(R.string.xy_resume)) }
                if (state.job.phase !in setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.STOPPED, JobPhase.COMPLETED)) {
                    StockSecondaryButton(onClick = { confirmation = XyDialog.STOP }, enabled = available) { Text(stringResource(R.string.xy_stop)) }
                    Text(stringResource(R.string.xy_stop_help))
                }
                if (printing && state.job.phase == JobPhase.COMPLETED) StockPrimaryButton(onClick = {
                    if (state.phase == XyCalibrationPhase.PRINTING) actions.reviewCalibrationPrint() else actions.reviewVerification()
                }, enabled = normal) { Text(stringResource(if (state.phase == XyCalibrationPhase.PRINTING) R.string.xy_review else R.string.xy_check)) }
            }
            if (state.phase == XyCalibrationPhase.APPLIED) {
                StockPrimaryButton(actions::exitCalibration, enabled = normal) { Text(stringResource(R.string.xy_exit)) }
            }
            if (state.phase == XyCalibrationPhase.EXITED) {
                Text(stringResource(R.string.xy_verify_help))
                if (state.fdm?.extruders?.all { it.nozzleDiameter == 0.4 } == true)
                    StockPrimaryButton(onClick = { confirmation = XyDialog.VERIFY }, enabled = normal) { Text(stringResource(R.string.xy_verify)) }
                StockCheckRow(visualChecked, R.string.xy_alignment_review) { visualChecked = it }
                StockSecondaryButton(actions::finish, enabled = normal && visualChecked) { Text(stringResource(R.string.xy_skip)) }
            }
            if (state.phase == XyCalibrationPhase.CHECK_RESULT) {
                Text(stringResource(R.string.guide_calibration_a400_leveling_xy_observe_check_model_title), style = MaterialTheme.typography.titleLarge)
                StockCheckRow(visualChecked, R.string.xy_visual_check) { visualChecked = it }
                if (recalibrate != null) StockSecondaryButton({ confirmation = XyDialog.RETRY }, enabled = normal) {
                    Text(stringResource(R.string.guide_xy_recalibrate))
                }
                StockPrimaryButton(actions::finish, enabled = normal && visualChecked) { Text(stringResource(R.string.xy_finish)) }
            }
            if (cancellable) StockSecondaryButton(onClick = { confirmation = XyDialog.CANCEL }) { Text(stringResource(R.string.calibration_cancel)) }
        } }
        Box(Modifier.weight(1f)) { Panel(stringResource(R.string.xy_reports)) {
            if (state.phase == XyCalibrationPhase.CHECK_RESULT ||
                state.phase == XyCalibrationPhase.EXITED && state.fdm?.extruders?.all { it.nozzleDiameter == 0.4 } == true) {
                XyPatternPreview(Modifier.fillMaxWidth().height(230.dp), frames = true)
            }
            state.fdm?.extruders?.sortedBy { it.index }?.forEach { nozzle ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(if (nozzle.index == 0) R.drawable.stock_print_icon_nozzle_left_gray_64x64
                        else R.drawable.stock_print_icon_nozzle_right_gray_64x64), null, Modifier.size(64.dp))
                    Text(stringResource(R.string.xy_nozzle_report, if (nozzle.index == 0) "L" else "R",
                        nozzle.nozzleDiameter.toString(), nozzle.currentTemperature.toString(), nozzle.targetTemperature.toString()))
                }
            }
            state.bed?.zones?.forEach { zone ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(R.drawable.stock_print_icon_heated_bed_gray_64x64), null, Modifier.size(64.dp))
                    Text(stringResource(R.string.xy_bed_report, zone.index, zone.currentTemperature.toString(), zone.targetTemperature))
                }
            }
            if (printing && state.job.phase in setOf(JobPhase.WORKING, JobPhase.PAUSED)) {
                val adjustmentsEnabled = normal && !state.job.emergencyStopReported
                state.fdm?.extruders?.sortedBy { it.index }?.forEach { nozzle ->
                    val extruder = Extruder.entries.single { it.wireValue == nozzle.index }
                    AdjustmentEditor(stringResource(if (extruder == Extruder.LEFT) R.string.adjustment_left_temperature else R.string.adjustment_right_temperature),
                        listOf(nozzle.targetTemperature.toInt()), 0..300, "°C", adjustmentsEnabled) {
                        actions.setNozzleTemperature(extruder, it)
                    }
                }
                state.bed?.let { bedStatus ->
                    bedStatus.zones.singleOrNull { it.index == 0 }?.let { center ->
                        Text(stringResource(if (bedStatus.workMode == 0) R.string.adjustment_bed_center else R.string.adjustment_bed_global))
                        AdjustmentEditor(stringResource(R.string.adjustment_bed_temperature), listOf(center.targetTemperature),
                            if (bedStatus.workMode == 0) 0..110 else 0..80, "°C", adjustmentsEnabled, actions::setBedTemperature)
                    }
                }
                val paused = state.job.phase == JobPhase.PAUSED
                if (state.fdm?.extruders?.count { it.activeStatus == 1 } != 1)
                    Text(stringResource(R.string.filament_load_no_active_nozzle))
                FilamentRefillControls(state.filamentRefill, adjustmentsEnabled, paused, actions::prepareFilament, load = {
                    state.filamentRefill?.nozzle?.let { nozzle ->
                        actions.loadFilament(Extruder.entries.single { it.wireValue == nozzle.index })
                    }
                })
            }
            state.offsets?.let { offsets ->
                for ((axis, label) in listOf(0 to "X", 1 to "Y", 2 to "Z")) Text(stringResource(R.string.xy_offset_report, label,
                    offsets.original?.singleOrNull { it.axis == axis }?.value?.toString() ?: "—",
                    offsets.requested?.singleOrNull { it.axis == axis }?.value?.toString() ?: "—",
                    offsets.observed?.singleOrNull { it.axis == axis }?.value?.toString() ?: "—"))
            }
            ControllerFaults(state.faults)
            (state.error ?: state.job.error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } }
    }
}
