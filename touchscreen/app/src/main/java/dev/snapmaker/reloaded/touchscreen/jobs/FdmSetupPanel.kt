@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.BedCalibrationGrid
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.BedStatus
import dev.snapmaker.reloaded.protocol.FdmStatus
import dev.snapmaker.reloaded.touchscreen.ControllerFaults
import dev.snapmaker.reloaded.touchscreen.Panel
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.StockCheckRow
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.R

private val SETUP_BED_GRIDS = listOf(3, 5, 9)

@Composable
fun FdmSetupPanel(owner: FdmSetupOwner, connect: (action: () -> Unit) -> Unit, back: () -> Unit,
    connectionsAllowed: Boolean = true, banner: @Composable () -> Unit = {},
    fixtures: @Composable (FdmSetupSession, Boolean, Boolean) -> Unit = { _, _, _ -> }) {
    val managedConnection = LocalManagedConnection.current
    val session by owner.session.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    val busy by owner.busy.collectAsStateWithLifecycle()
    val error by owner.error.collectAsStateWithLifecycle()
    var confirmClose by rememberSaveable { mutableStateOf(false) }
    var confirmStartOver by rememberSaveable { mutableStateOf(false) }
    if (confirmClose) StockConfirmDialog(stringResource(R.string.fdm_setup_close),
        stringResource(R.string.fdm_setup_close_help), stringResource(R.string.fdm_setup_close),
        { confirmClose = false; owner.close() }, { confirmClose = false })
    if (confirmStartOver) StockConfirmDialog(stringResource(R.string.fdm_setup_restart),
        stringResource(R.string.fdm_setup_restart_help), stringResource(R.string.fdm_setup_restart),
        { confirmStartOver = false; if (managedConnection) owner.restart() else connect { owner.connect(startOver = true) } },
        { confirmStartOver = false }, confirmEnabled = !busy && connectionsAllowed)
    Column(Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StockPageHeader(stringResource(R.string.fdm_setup_title), back)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
        banner()
        if (!hasSession) {
            Text(stringResource(R.string.fdm_setup_help))
            SetupMilestones(FdmSetupMilestone.NONE)
            Text(stringResource(R.string.fdm_setup_progress_help))
        }
        if (!hasSession && !LocalManagedConnection.current) {
            SetupButton(R.string.fdm_setup_connect_restore, !busy && connectionsAllowed) { connect { owner.connect() } }
            SetupButton(R.string.fdm_setup_restart, !busy && connectionsAllowed) { confirmStartOver = true }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        session?.let { core -> key(core) {
            val setup by core.state.collectAsStateWithLifecycle()
            val available = setup.connected && !setup.busy && !busy
            if (LocalManagedConnection.current && setup.stage == FdmSetupStage.COMPLETE)
                SetupButton(R.string.fdm_setup_restart, available && !setup.uncertain) { confirmStartOver = true }
            val loading = if (setup.stage == FdmSetupStage.LOADING) core.loading.state.collectAsStateWithLifecycle().value else null
            val z = if (setup.stage == FdmSetupStage.Z) core.z.state.collectAsStateWithLifecycle().value else null
            val xy = if (setup.stage == FdmSetupStage.XY) core.xy.state.collectAsStateWithLifecycle().value else null
            if (!setup.connected || setup.stage != FdmSetupStage.XY || xy == null || xy.job.emergencyStopReported ||
                xy.job.phase in setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED))
                if (!LocalManagedConnection.current) StockSecondaryButton({ confirmClose = true }) { Text(stringResource(R.string.fdm_setup_close)) }
            val showMilestones = when (setup.stage) {
                FdmSetupStage.LOADING -> loading?.phase == FdmSetupLoadingPhase.READY
                FdmSetupStage.Z -> z?.phase == ZCalibrationPhase.READY
                FdmSetupStage.XY -> xy?.phase == XyCalibrationPhase.READY
                FdmSetupStage.COMPLETE -> true
                else -> false
            }
            if (showMilestones) {
                if (setup.stage == FdmSetupStage.COMPLETE)
                    Image(painterResource(R.drawable.precision_pic_a400_complete_clap), null,
                        Modifier.align(Alignment.CenterHorizontally).size(148.dp))
                else Text(stringResource(R.string.fdm_setup_help))
                SetupMilestones(setup.completedMilestone)
            }
            Text(stringResource(R.string.fdm_setup_stage, stringResource(when (setup.stage) {
                FdmSetupStage.LOADING -> R.string.fdm_setup_loading_title
                FdmSetupStage.Z -> R.string.fdm_setup_z_title
                FdmSetupStage.BED -> R.string.fdm_setup_bed_title
                FdmSetupStage.XY -> R.string.xy_title
                FdmSetupStage.COMPLETE -> R.string.precision_completed
                FdmSetupStage.DISCONNECTED -> R.string.calibration_disconnected
            })))
            Text(stringResource(when (setup.completedMilestone) {
                FdmSetupMilestone.NONE -> R.string.fdm_setup_progress_none
                FdmSetupMilestone.LOADED -> R.string.fdm_setup_progress_loaded
                FdmSetupMilestone.Z_AND_BED -> R.string.fdm_setup_progress_calibrated
                FdmSetupMilestone.COMPLETE -> R.string.fdm_setup_progress_complete
            }))
            if (setup.uncertain) Text(stringResource(R.string.fdm_setup_unknown), color = MaterialTheme.colorScheme.error)
            when (setup.stage) {
                FdmSetupStage.LOADING -> SetupLoading(loading!!, owner, available && !setup.uncertain)
                FdmSetupStage.Z -> SetupZ(z!!, owner, available, setup.uncertain)
                FdmSetupStage.BED -> SetupBed(core, owner, available, setup.uncertain)
                FdmSetupStage.XY -> SetupXy(xy!!, owner, available, setup.uncertain)
                FdmSetupStage.COMPLETE -> SetupButton(R.string.xy_finish, available && !setup.uncertain) {
                    owner.close(back)
                }
                else -> Text(stringResource(R.string.calibration_disconnected))
            }
            fixtures(core, available, setup.uncertain)
            setup.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text(stringResource(R.string.fdm_setup_close_help))
    }
        }
}

@Composable
private fun SetupMilestones(completed: FdmSetupMilestone) {
    val steps = listOf(
        R.drawable.pic_initialize_dual_extrusion_module_load_filament_578x434 to stringResource(R.string.fdm_setup_loading_title),
        R.drawable.pic_guide_initialize_dual_extrusion_module_z_offset_calibration_and_heated_bed_leveling_578x434 to
            (stringResource(R.string.fdm_setup_z_title) + " + " + stringResource(R.string.fdm_setup_bed_title)),
        R.drawable.pic_initialize_dual_extrusion_module_xy_offset_calibration_578x434 to stringResource(R.string.xy_title),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        steps.forEachIndexed { index, (image, label) ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Image(painterResource(image), null, Modifier.width(280.dp).aspectRatio(578f / 434f).clip(RoundedCornerShape(12.dp)))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (index < completed.ordinal) Image(painterResource(R.drawable.stock_settings_blue_tick), null, Modifier.size(40.dp))
                    Text(label, color = if (index == completed.ordinal) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

@Composable
private fun SetupLoading(state: FdmSetupLoadingState, owner: FdmSetupOwner, available: Boolean) {
    val enabled = available && !state.busy && state.connected
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.weight(1f)) { Panel(stringResource(R.string.fdm_setup_loading_title)) {
            if (state.phase == FdmSetupLoadingPhase.UNKNOWN) Text(stringResource(R.string.fdm_setup_unknown))
            if (state.phase == FdmSetupLoadingPhase.READY) {
                Text(stringResource(R.string.fdm_setup_loading_help))
                val confirmed = setupReadiness(enabled)
                SetupButton(R.string.fdm_setup_prepare_loading, enabled && confirmed) { owner.perform { loading.prepare() } }
            }
            if (state.selected != null) {
                Text(stringResource(if (state.selected?.wireValue == 0) R.string.stock_nozzle_l else R.string.stock_nozzle_r))
                Text(stringResource(R.string.fdm_setup_loading_repeat))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SetupButton(R.string.fdm_setup_load, enabled && state.canLoad) { owner.perform { loading.load() } }
                    SetupButton(R.string.fdm_setup_confirm_loaded, enabled && state.canConfirmLoaded) { owner.perform { loading.confirmLoaded() } }
                }
            }
            Text(stringResource(R.string.fdm_setup_loading_counts, state.leftLoads, state.rightLoads))
            if (state.phase == FdmSetupLoadingPhase.COMPLETE)
                SetupButton(R.string.fdm_setup_next_z, enabled) { owner.perform { advance() } }
        } }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (state.phase == FdmSetupLoadingPhase.LEFT || state.phase == FdmSetupLoadingPhase.RIGHT) {
                Image(painterResource(if (state.phase == FdmSetupLoadingPhase.LEFT)
                    R.drawable.pic_initialize_dual_extrusion_module_load_filament_load_left_nozzle_578x434
                    else R.drawable.pic_initialize_dual_extrusion_module_load_filament_load_right_nozzle_578x434), null,
                    Modifier.width(578.dp).aspectRatio(578f / 434f).clip(RoundedCornerShape(12.dp)))
            }
            SetupReports(state.fdm, state.bed, state.faults, state.error, filament = true)
        }
    }
}

@Composable
private fun SetupZ(state: ZCalibrationState, owner: FdmSetupOwner, available: Boolean, uncertain: Boolean) {
    val enabled = available && state.connected && !state.busy
    val normal = enabled && !uncertain
    Panel(stringResource(R.string.fdm_setup_z_title)) {
        if (state.phase in setOf(ZCalibrationPhase.ACTIVE, ZCalibrationPhase.READY_TO_SAVE))
            ZCalibrationIllustration(null, state.completedSteps)
        if (state.phase == ZCalibrationPhase.UNKNOWN) Text(stringResource(R.string.calibration_unknown))
        if (state.phase == ZCalibrationPhase.READY) {
            Text(stringResource(R.string.fdm_setup_z_help))
            val confirmed = setupReadiness(normal)
            SetupButton(R.string.fdm_setup_begin_z, normal && confirmed) { owner.perform { z.begin(ZCalibrationProcedure.AUTOMATIC) } }
        }
        if (state.procedure != null) Text(stringResource(R.string.z_calibration_progress, state.completedSteps, 2))
        if (state.phase == ZCalibrationPhase.ACTIVE)
            SetupButton(R.string.stock_next, normal) { owner.perform { z.next() } }
        if (state.phase == ZCalibrationPhase.READY_TO_SAVE)
            SetupButton(R.string.lsr_save, normal) { owner.perform { z.save() } }
        if (state.phase == ZCalibrationPhase.ACCEPTED) {
            Text(stringResource(R.string.z_calibration_acceptance_help))
            SetupButton(R.string.fdm_setup_next_bed, normal) { owner.perform { advance() } }
        }
        if (state.procedure != null && state.phase in setOf(ZCalibrationPhase.ACTIVE, ZCalibrationPhase.READY_TO_SAVE, ZCalibrationPhase.UNKNOWN))
            SetupButton(R.string.calibration_cancel, enabled) { owner.perform { z.cancel() } }
        if (state.phase == ZCalibrationPhase.CANCELLED) Text(stringResource(R.string.fdm_setup_cancelled))
    }
    SetupReports(state.fdm, null, state.faults, state.error)
}

@Composable
private fun SetupBed(core: FdmSetupSession, owner: FdmSetupOwner, available: Boolean, uncertain: Boolean) {
    val state by core.bed.state.collectAsStateWithLifecycle()
    val enabled = available && state.connected && !state.busy
    var grid by rememberSaveable { mutableIntStateOf(3) }
    val route = remember(state.grid, grid) { BedCalibrationGrid(state.grid ?: grid) }
    Panel(stringResource(R.string.fdm_setup_bed_title)) {
        when (state.phase) {
            AutoBedCalibrationPhase.FAILED -> Text(stringResource(R.string.calibration_failed))
            AutoBedCalibrationPhase.UNKNOWN -> Text(stringResource(R.string.calibration_unknown))
            AutoBedCalibrationPhase.ABORTING -> Text(stringResource(R.string.auto_calibration_aborting))
            AutoBedCalibrationPhase.PREPARED -> Image(painterResource(R.drawable.precision_bed_heating), null, Modifier.size(112.dp))
            else -> Unit
        }
        if (state.phase == AutoBedCalibrationPhase.READY) {
            Text(stringResource(R.string.fdm_setup_bed_help))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SETUP_BED_GRIDS.forEach { size -> FilterChip(grid == size, { grid = size }, enabled = enabled && !uncertain,
                    label = { Text(stringResource(R.string.calibration_grid, size)) }) }
            }
            val confirmed = setupReadiness(enabled && !uncertain)
            SetupButton(R.string.fdm_setup_prepare_bed, enabled && !uncertain && confirmed) { owner.perform { prepareBed(grid) } }
        }
        if (state.phase == AutoBedCalibrationPhase.PREPARED) {
            Text(stringResource(if (state.temperaturesReady) R.string.auto_calibration_temperatures_ready else R.string.auto_calibration_temperatures_waiting))
            SetupButton(R.string.stock_next, enabled && !uncertain && state.temperaturesReady) { owner.perform { bed.startProbing() } }
        }
        if (state.grid != null && state.phase != AutoBedCalibrationPhase.PREPARED) {
            Text(stringResource(R.string.auto_calibration_progress, state.coverage, route.totalPoints))
            CalibrationGrid(route, state.reportedPoints, state.activePoint)
        }
        if (state.phase == AutoBedCalibrationPhase.PROBED)
            SetupButton(R.string.lsr_save, enabled && !uncertain) { owner.perform { bed.save() } }
        if (state.phase in setOf(AutoBedCalibrationPhase.PREPARED, AutoBedCalibrationPhase.PROBING, AutoBedCalibrationPhase.PROBED,
                AutoBedCalibrationPhase.FAILED, AutoBedCalibrationPhase.UNKNOWN))
            SetupButton(R.string.calibration_cancel, enabled) { owner.perform { bed.cancel() } }
        if (state.phase == AutoBedCalibrationPhase.SAVED)
            SetupButton(R.string.fdm_setup_next_xy, enabled && !uncertain) { owner.perform { advance() } }
        if (state.phase == AutoBedCalibrationPhase.CANCELLED) Text(stringResource(R.string.fdm_setup_cancelled))
    }
    SetupReports(state.fdm, state.bed, state.faults, state.error)
}

@Composable
private fun SetupXy(state: XyCalibrationState, owner: FdmSetupOwner, available: Boolean, uncertain: Boolean) {
    XyCalibrationWorkflow(state, owner, available, sessionOpen = true, uncertain = uncertain)
    if (state.phase == XyCalibrationPhase.FINISHED)
        SetupButton(R.string.xy_finish, available && !state.busy && !uncertain) { owner.perform { advance() } }
    if (state.phase == XyCalibrationPhase.CANCELLED) Text(stringResource(R.string.fdm_setup_cancelled))
}

@Composable
private fun setupReadiness(enabled: Boolean): Boolean {
    var cleanup by rememberSaveable { mutableStateOf(false) }
    var nozzles by rememberSaveable { mutableStateOf(false) }
    var bed by rememberSaveable { mutableStateOf(false) }
    StockCheckRow(cleanup, R.string.xy_cleanup, enabled) { cleanup = it }
    StockCheckRow(nozzles, R.string.xy_nozzles, enabled) { nozzles = it }
    StockCheckRow(bed, R.string.xy_bed, enabled) { bed = it }
    return cleanup && nozzles && bed
}

@Composable
private fun SetupButton(label: Int, enabled: Boolean, click: () -> Unit) {
    StockPrimaryButton(click, enabled = enabled) { Text(stringResource(label)) }
}

@Composable
private fun SetupReports(fdm: FdmStatus?, bed: BedStatus?, faults: FaultObservation?, error: String?, filament: Boolean = false) {
    Panel(stringResource(R.string.xy_reports)) {
        fdm?.extruders?.sortedBy { it.index }?.forEach { nozzle ->
            val label = if (nozzle.index == 0) "L" else "R"
            Text(stringResource(R.string.xy_nozzle_report, label, nozzle.nozzleDiameter.toString(),
                nozzle.currentTemperature.toString(), nozzle.targetTemperature.toString()))
            if (filament) Text(stringResource(R.string.fdm_setup_filament_report, label,
                stringResource(if (nozzle.filamentStatus == 0) R.string.fdm_setup_present else R.string.fdm_setup_absent)))
        }
        bed?.zones?.forEach { zone -> Text(stringResource(R.string.xy_bed_report, zone.index, zone.currentTemperature.toString(), zone.targetTemperature)) }
        ControllerFaults(faults)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
