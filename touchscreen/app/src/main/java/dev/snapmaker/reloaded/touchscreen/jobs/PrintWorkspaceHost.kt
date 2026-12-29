package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.machining.MachiningMachine
import dev.snapmaker.reloaded.touchscreen.machining.MachiningSetupPanel
import dev.snapmaker.reloaded.touchscreen.machining.MachiningWorkspace

internal class WorkspacePrefsState(
    private val application: Application,
) {
    var bedSettings by mutableStateOf(BedLevelingSettings.read(application))
    var zProcedure by mutableStateOf(readZCalibrationProcedure(application))
    var xySettings by mutableStateOf(XyCalibrationSettings.read(application))

    fun updateBed(value: BedLevelingSettings) { value.save(application); bedSettings = value }
    fun updateZ(value: dev.snapmaker.reloaded.control.ZCalibrationProcedure) { zProcedure = value; saveZCalibrationProcedure(application, value) }
    fun updateXy(value: XyCalibrationSettings) { xySettings = value; value.save(application) }
}

@Composable
internal fun rememberWorkspacePrefs(): WorkspacePrefsState {
    val application = LocalContext.current.applicationContext as Application
    return remember(application) { WorkspacePrefsState(application) }
}

@Composable
internal fun PrintWorkspaceLoading(
    state: JobLibraryState,
    import: () -> Unit,
    remove: (StoredJob) -> Unit,
    cancel: () -> Unit,
) {
    Column {
        Text(stringResource(R.string.print_owner_connecting), Modifier.padding(24.dp))
        JobLibraryScreen(state, import, remove, cancel, modificationAllowed = false)
    }
}

/** Shared route body shared by machine and simulator PrintWorkspace implementations. */
@Composable
internal fun PrintWorkspaceHost(
    service: BasePrintService,
    prefs: WorkspacePrefsState,
    route: String,
    onRouteChange: (String) -> Unit,
    canOpen: (String) -> Boolean,
    allowRoute: (String) -> Boolean,
    headId: Int?,
    machiningPage: Boolean,
    printHasRecord: Boolean,
    machining: MachiningMachine?,
    connect: (() -> Unit) -> Unit,
    emergencyRequest: Long,
    emergencyAllowed: Boolean,
    openEmergencyRecovery: () -> Unit,
    back: () -> Unit,
    leave: () -> Unit,
    home: () -> Unit,
    banner: @Composable () -> Unit = {},
    xyFixtures: @Composable (dev.snapmaker.reloaded.job.XyCalibrationState) -> Unit = {},
    hotendFixtures: @Composable (dev.snapmaker.reloaded.control.HotendReplacementState) -> Unit = {},
    emergencyFixtures: @Composable (dev.snapmaker.reloaded.control.EmergencyStopState) -> Unit = {},
    fdmSetupFixtures: @Composable (dev.snapmaker.reloaded.job.FdmSetupSession, Boolean, Boolean) -> Unit = { _, _, _ -> },
    customRouteContent: (@Composable () -> Boolean)? = null,
    printContent: @Composable () -> Unit,
) {
    if (machiningPage && !printHasRecord) {
        if (route == "machiningSetup") MachiningSetupPanel(machining, back)
        else MachiningWorkspace(machining, route, back, dryer = { onRouteChange("dryer") })
        return
    }
    if (route == "menu") {
        CalibrationMenu(
            back = back,
            headId = headId,
            enabled = canOpen,
            select = onRouteChange,
            bedSettings = prefs.bedSettings,
            updateBedSettings = prefs::updateBed,
            zProcedure = prefs.zProcedure,
            updateZProcedure = prefs::updateZ,
            xySettings = prefs.xySettings,
            updateXySettings = prefs::updateXy,
        )
        return
    }
    if (customRouteContent != null && customRouteContent()) return
    when {
        route == "emergency" && allowRoute("emergency") ->
            EmergencyStopPanel(
                service.emergencyStop,
                connect,
                back = leave,
                openRecovery = openEmergencyRecovery,
                alarmEnabled = emergencyRequest == 0L,
                connectionsAllowed = emergencyAllowed,
                banner = banner,
                fixtures = emergencyFixtures,
            )
        route == "parameters" && !printHasRecord ->
            CalibrationParametersPanel(service.maintenance, connect, back = leave, connectionsAllowed = canOpen("maintenance"))
        route == "hotendReplacement" && allowRoute("hotendReplacement") ->
            HotendReplacementPanel(
                service.hotendReplacement,
                connect,
                back = leave,
                openZCalibration = { onRouteChange("zCalibration") },
                connectionsAllowed = canOpen("hotendReplacement"),
                banner = banner,
                fixtures = hotendFixtures,
            )
        route == "xyCalibration" && allowRoute("xyCalibration") ->
            XyCalibrationPanel(
                service.xyCalibration,
                connect,
                back = leave,
                connectionsAllowed = canOpen("xyCalibration"),
                initialMaterial = prefs.xySettings.material,
                initialTargets = prefs.xySettings.targets,
                banner = banner,
                fixtures = xyFixtures,
            )
        route == "setup" && allowRoute("setup") ->
            FdmSetupPanel(
                service.setup,
                connect,
                back = leave,
                connectionsAllowed = canOpen("setup"),
                banner = banner,
                fixtures = fdmSetupFixtures,
            )
        else -> printContent()
    }
}
