package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.control.ModuleReplacementPhase
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import dev.snapmaker.reloaded.touchscreen.WorkspaceSection
import dev.snapmaker.reloaded.touchscreen.collectProjectedWithLifecycle
import dev.snapmaker.reloaded.touchscreen.machining.activeHead
import dev.snapmaker.reloaded.touchscreen.machining.machiningHeads
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Binding and navigation do not open the controller connection. */
@Composable
fun PrintWorkspace(
    state: JobLibraryState,
    consumePrintRequest: () -> Unit,
    import: () -> Unit,
    beforeSimulation: suspend () -> Unit,
    remove: (StoredJob) -> Unit,
    cancel: () -> Unit,
    rename: (StoredJob, String) -> Unit,
    removeAll: (List<StoredJob>) -> Unit,
    section: WorkspaceSection,
    back: () -> Unit,
    home: () -> Unit,
    requestedRoute: String? = null,
    emergencyRequest: Long = 0,
) {
    val prefs = rememberWorkspacePrefs()
    val application = LocalContext.current.applicationContext as Application
    val factory = remember(application) { ViewModelProvider.AndroidViewModelFactory(application) }
    val connector: MachinePrintViewModel = viewModel(factory = factory)
    val service by connector.service.collectAsStateWithLifecycle()
    val bound = service ?: return PrintWorkspaceLoading(state, import, remove, cancel)
    val scope = rememberCoroutineScope()
    val connectionSummary by bound.connection.state.collectProjectedWithLifecycle {
        (it.connection == ConnectionState.CONNECTED) to it.snapshot?.modules
    }
    val (connectionConnected, modules) = connectionSummary
    val printBusy by bound.owner.busy.collectAsStateWithLifecycle()
    val printHasRecord by bound.owner.hasRecord.collectAsStateWithLifecycle()
    val maintenanceBusy by bound.maintenance.state.collectProjectedWithLifecycle { it.busy }
    val maintenanceHasSession by bound.maintenance.hasSession.collectAsStateWithLifecycle()
    val dryerBusy by bound.dryer.state.collectProjectedWithLifecycle { it.busy }
    val dryerHasSession by bound.dryer.hasSession.collectAsStateWithLifecycle()
    val zBusy by bound.zCalibration.state.collectProjectedWithLifecycle { it.busy }
    val zHasSession by bound.zCalibration.hasSession.collectAsStateWithLifecycle()
    val autoBusy by bound.autoCalibration.state.collectProjectedWithLifecycle { it.busy }
    val autoHasSession by bound.autoCalibration.hasSession.collectAsStateWithLifecycle()
    val manualBusy by bound.manualCalibration.state.collectProjectedWithLifecycle { it.busy }
    val manualHasSession by bound.manualCalibration.hasSession.collectAsStateWithLifecycle()
    val xyBusy by bound.xyCalibration.state.collectProjectedWithLifecycle { it.busy }
    val xyHasSession by bound.xyCalibration.hasSession.collectAsStateWithLifecycle()
    val moduleActive by bound.moduleReplacement.state.collectProjectedWithLifecycle { it.busy || it.phase != ModuleReplacementPhase.DISCONNECTED }
    val replacementBusy by bound.hotendReplacement.state.collectProjectedWithLifecycle { it.busy }
    val replacementHasSession by bound.hotendReplacement.hasSession.collectAsStateWithLifecycle()
    val setupBusy by bound.setup.busy.collectAsStateWithLifecycle()
    val setupHasSession by bound.setup.hasSession.collectAsStateWithLifecycle()
    val emergencyBusy by bound.emergencyStop.state.collectProjectedWithLifecycle { it.busy }
    val emergencyHasSession by bound.emergencyStop.hasSession.collectAsStateWithLifecycle()
    val printSummary by bound.owner.state.collectProjectedWithLifecycle { it.connected to (it.identity == null) }
    val (printConnected, printIdle) = printSummary
    val activeRoutes = listOfNotNull(
        "maintenance".takeIf { maintenanceHasSession || maintenanceBusy },
        "dryer".takeIf { dryerHasSession || dryerBusy },
        "zCalibration".takeIf { zHasSession || zBusy },
        "automatic".takeIf { autoHasSession || autoBusy },
        "manual".takeIf { manualHasSession || manualBusy },
        "xyCalibration".takeIf { xyHasSession || xyBusy },
        "moduleReplacement".takeIf { moduleActive },
        "hotendReplacement".takeIf { replacementHasSession || replacementBusy },
        "setup".takeIf { setupHasSession || setupBusy },
        "emergency".takeIf { emergencyHasSession || emergencyBusy },
    )
    fun canOpen(target: String) = connectionConnected && (bound.canChangeWorkflow || activeRoutes.singleOrNull() == target)
    var route by rememberSaveable(section, requestedRoute) {
        mutableStateOf(
            requestedRoute ?: when (section) {
                WorkspaceSection.CONTROL -> "maintenance"
                WorkspaceSection.FILES -> "files"
                else -> "menu"
            }
        )
    }
    fun leave() { if (section != WorkspaceSection.CALIBRATION) back() else route = "menu" }
    var handedOff by remember(bound) { mutableLongStateOf(0L) }
    EmergencyHandoff(emergencyRequest, beforeSimulation, bound::closeForEmergency) {
        route = "emergency"
        handedOff = emergencyRequest
    }
    val machining by bound.machining.collectAsStateWithLifecycle()
    val head = modules?.activeHead()
    val machiningPage = head?.deviceId in machiningHeads && route in setOf("maintenance", "menu", "laserParameters", "machiningSetup")
    var retryModule by remember { mutableIntStateOf(0) }
    LaunchedEffect(route, connectionConnected, emergencyRequest, handedOff, retryModule, machiningPage && printHasRecord, if (machiningPage) modules else null) {
        if ((route == "moduleReplacement" || machiningPage) && printHasRecord) return@LaunchedEffect
        if (connectionConnected && (emergencyRequest == 0L || handedOff == emergencyRequest)) try {
            bound.activate(when {
                machiningPage -> "machining"
                route == "menu" -> "files"
                route == "parameters" -> "maintenance"
                else -> route
            })
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            bound.reportError(failure.message ?: "Workflow unavailable")
        }
    }
    val connect: (() -> Unit) -> Unit = { action ->
        scope.launch {
            try { bound.activate("files"); action() }
            catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                bound.reportError(failure.message ?: "Workflow unavailable")
            }
        }
    }
    val menuHeadId = modules?.singleOrNull { it.deviceId in setOf(0, 13) && it.status == 2 }?.deviceId
    val resolvedMachine = machining?.takeIf { it.valid && it.head == head && it.snapshot.modules == modules }
    PrintWorkspaceHost(
        service = bound,
        prefs = prefs,
        route = route,
        onRouteChange = { route = it },
        canOpen = ::canOpen,
        allowRoute = { !printHasRecord },
        headId = menuHeadId,
        machiningPage = machiningPage,
        printHasRecord = printHasRecord,
        machining = resolvedMachine,
        connect = connect,
        emergencyRequest = emergencyRequest,
        emergencyAllowed = !printConnected && !printBusy && activeRoutes.all { it == "emergency" },
        openEmergencyRecovery = { route = "files" },
        back = back,
        leave = ::leave,
        home = home,
        customRouteContent = {
            if (printHasRecord) false else when (route) {
                "maintenance" -> { MaintenancePanel(bound.maintenance, connect, back = ::leave, connectionsAllowed = canOpen("maintenance"), initialTab = 2, openDryer = { if (canOpen("dryer")) route = "dryer" }); true }
                "dryer" -> { DryerPanel(bound.dryer, connect, back = { route = "maintenance" }, connectionsAllowed = canOpen("dryer")); true }
                "zCalibration" -> { ZCalibrationPanel(bound.zCalibration, connect, back = ::leave, home = home, connectionsAllowed = canOpen("zCalibration"), initialProcedure = prefs.zProcedure); true }
                "automatic" -> { AutomaticCalibrationPanel(bound.autoCalibration, connect, back = ::leave, home = home, connectionsAllowed = canOpen("automatic"), initialGrid = prefs.bedSettings.grid, initialBedTemperature = prefs.bedSettings.temperature); true }
                "manual" -> { ManualCalibrationPanel(bound.manualCalibration, connect, back = ::leave, home = home, connectionsAllowed = canOpen("manual"), initialGrid = prefs.bedSettings.grid); true }
                "moduleReplacement" -> { ModuleReplacementPanel(bound, connectionConnected, back = ::leave, home = home, release = connect, retry = { retryModule++ }, select = { route = it }); true }
                else -> false
            }
        },
        printContent = {
            Column {
                if (printIdle) StockPageHeader(stringResource(R.string.stock_files), back, height = 104.dp, titleWeight = FontWeight.Normal)
                SharedPrintWorkspace(
                    state, consumePrintRequest, import, remove, cancel, bound.owner,
                    connect = connect, home = home, rename = rename, removeAll = removeAll,
                    connectionsAllowed = connectionConnected && (activeRoutes.isEmpty() || bound.canChangeWorkflow),
                )
            }
        },
    )
}
