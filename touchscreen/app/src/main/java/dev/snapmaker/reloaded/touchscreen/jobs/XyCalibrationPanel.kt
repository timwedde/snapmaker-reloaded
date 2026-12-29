package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.XyHeatingTargets
import dev.snapmaker.reloaded.touchscreen.XyCalibrationMaterial
import dev.snapmaker.reloaded.job.XyCalibrationState
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.WorkflowPanelScaffold
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun XyCalibrationPanel(owner: XyCalibrationOwner, connect: (action: () -> Unit) -> Unit, back: () -> Unit,
    connectionsAllowed: Boolean = true, banner: @Composable () -> Unit = {},
    fixtures: @Composable (XyCalibrationState) -> Unit = {}, initialMaterial: XyCalibrationMaterial = XyCalibrationMaterial.PLA,
    initialTargets: XyHeatingTargets = XyHeatingTargets.PLA) {
    val state by owner.state.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    var confirmClose by remember { mutableStateOf(false) }
    if (confirmClose) StockConfirmDialog(stringResource(R.string.calibration_close), stringResource(R.string.xy_close_help),
        stringResource(R.string.calibration_close), { confirmClose = false; owner.close() }, { confirmClose = false })
    WorkflowPanelScaffold(
        title = R.string.xy_title,
        back = back,
        hasSession = hasSession,
        busy = state.busy,
        connectLabel = R.string.xy_connect,
        closeLabel = R.string.calibration_close,
        connectionsAllowed = connectionsAllowed,
        showClose = !state.connected || state.job.emergencyStopReported ||
            state.job.phase in setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED),
        onConnect = { connect(owner::connect) },
        onClose = { confirmClose = true },
        banner = banner,
        outerSpacing = 10.dp,
        headerActionsInHeader = true,
    ) {
        if (state.phase == dev.snapmaker.reloaded.job.XyCalibrationPhase.READY) Text(stringResource(R.string.xy_help))
        XyCalibrationWorkflow(state, owner, true, hasSession, recalibrate = { owner.close(); back() }, initialMaterial = initialMaterial, initialTargets = initialTargets)
        fixtures(state)
        if (!LocalManagedConnection.current) Text(stringResource(R.string.xy_close_help))
    }
}
