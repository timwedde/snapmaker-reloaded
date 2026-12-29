package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Application
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.job.FilamentRefillStep
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.simulator.JobScenario
import dev.snapmaker.reloaded.touchscreen.DashboardViewModel
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import dev.snapmaker.reloaded.touchscreen.WorkspaceSection
import dev.snapmaker.reloaded.touchscreen.collectProjectedWithLifecycle
import dev.snapmaker.reloaded.touchscreen.machining.cncHeads
import kotlinx.coroutines.launch

@Composable
@OptIn(ExperimentalLayoutApi::class)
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
    val connector: DashboardViewModel = viewModel(factory = factory)
    val boundService by connector.service.collectAsStateWithLifecycle()
    val service = boundService ?: return PrintWorkspaceLoading(state, import, remove, cancel)
    val model = service.owner
    val simulation = service.printSimulation
    val uiScope = rememberCoroutineScope()
    val hasRecord by model.hasRecord.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val job by model.state.collectProjectedWithLifecycle { it.copy(servedThroughLine = null) }
    val maintenanceHasSession by service.maintenance.hasSession.collectAsStateWithLifecycle()
    val calibrationHasSession by service.calibration.hasSession.collectAsStateWithLifecycle()
    val autoCalibrationHasSession by service.autoCalibration.hasSession.collectAsStateWithLifecycle()
    val zCalibrationHasSession by service.zCalibration.hasSession.collectAsStateWithLifecycle()
    val xyCalibrationHasSession by service.xyCalibration.hasSession.collectAsStateWithLifecycle()
    val hotendReplacementHasSession by service.hotendReplacement.hasSession.collectAsStateWithLifecycle()
    val setupHasSession by service.setup.hasSession.collectAsStateWithLifecycle()
    val dryerHasSession by service.dryer.hasSession.collectAsStateWithLifecycle()
    val emergencyHasSession by service.emergencyStop.hasSession.collectAsStateWithLifecycle()
    val activeRoutes = listOfNotNull(
        "maintenance".takeIf { maintenanceHasSession }, "manual".takeIf { calibrationHasSession },
        "automatic".takeIf { autoCalibrationHasSession }, "zCalibration".takeIf { zCalibrationHasSession },
        "xyCalibration".takeIf { xyCalibrationHasSession }, "hotendReplacement".takeIf { hotendReplacementHasSession },
        "setup".takeIf { setupHasSession }, "emergency".takeIf { emergencyHasSession },
        "dryer".takeIf { dryerHasSession },
    )
    fun canOpen(target: String) = !job.connected && !hasRecord && !busy && activeRoutes.all { it == target }
    var route by rememberSaveable(section, requestedRoute) {
        mutableStateOf(
            requestedRoute ?: when (section) {
                WorkspaceSection.CONTROL -> "maintenance"
                WorkspaceSection.FILES -> "library"
                else -> "menu"
            }
        )
    }
    fun leave() { if (section != WorkspaceSection.CALIBRATION) back() else route = "menu" }
    EmergencyHandoff(emergencyRequest, beforeSimulation, service::closeForEmergency) { route = "emergency" }
    val machining by service.machining.collectAsStateWithLifecycle()
    val machiningMode = LocalWorkType.current != WorkType.FDM
    val machiningPage = !hasRecord && route in setOf("maintenance", "menu", "laserParameters", "machiningSetup") &&
        (machiningMode || route == "machiningSetup" || route == "laserParameters")
    val simConnect: (() -> Unit) -> Unit = { action -> uiScope.launch { beforeSimulation(); action() } }
    PrintWorkspaceHost(
        service = service,
        prefs = prefs,
        route = route,
        onRouteChange = { route = it },
        canOpen = ::canOpen,
        allowRoute = { target -> canOpen(target) },
        headId = 13,
        machiningPage = machiningPage,
        printHasRecord = hasRecord,
        machining = machining?.takeIf { it.valid && canOpen("machining") },
        connect = simConnect,
        emergencyRequest = emergencyRequest,
        emergencyAllowed = canOpen("emergency"),
        openEmergencyRecovery = { leave() },
        back = back,
        leave = ::leave,
        home = home,
        banner = { Text(stringResource(R.string.simulated_print_banner)) },
        xyFixtures = { xyState ->
            XyCalibrationFixtures(
                xyState,
                { service.xyCalibrationSimulation.simulateTemperaturesReady(service.xyCalibration) },
                { service.xyCalibrationSimulation.stepPrint(service.xyCalibration) },
                { service.xyCalibrationSimulation.finishSimulatedPrint(service.xyCalibration) },
                { service.xyCalibrationSimulation.simulateRefillTemperature(service.xyCalibration) },
                { service.xyCalibrationSimulation.simulateFilamentPresence(service.xyCalibration, it) },
            )
        },
        hotendFixtures = { HotendReplacementFixtures(it, service.hotendReplacementSimulation, service.hotendReplacement) },
        emergencyFixtures = { EmergencyStopFixtures(it, service.emergencyStopSimulation, service.emergencyStop) },
        fdmSetupFixtures = { core, available, uncertain ->
            FdmSetupFixtures(core, service.setupSimulation, service.setup, available, uncertain)
        },
        customRouteContent = {
            when {
                route == "manual" && canOpen("manual") -> { SimulatedManualCalibrationPanel(service.calibration, beforeSimulation, home = home, initialGrid = prefs.bedSettings.grid) { leave() }; true }
                route == "maintenance" && !hasRecord && !machiningMode -> { SimulatedMaintenancePanel(service.maintenance, service.maintenanceSimulation, beforeSimulation, connectionsAllowed = canOpen("maintenance"), openDryer = { if (canOpen("dryer")) route = "dryer" }) { leave() }; true }
                route == "automatic" && canOpen("automatic") -> { SimulatedAutomaticCalibrationPanel(service.autoCalibration, service.autoCalibrationSimulation, beforeSimulation, home = home, initialGrid = prefs.bedSettings.grid, initialBedTemperature = prefs.bedSettings.temperature) { leave() }; true }
                route == "zCalibration" && canOpen("zCalibration") -> { SimulatedZCalibrationPanel(service.zCalibration, beforeSimulation, home = home, initialProcedure = prefs.zProcedure) { leave() }; true }
                route == "dryer" && canOpen("dryer") -> { SimulatedDryerPanel(service.dryer, service.dryerSimulation, beforeSimulation) { route = "maintenance" }; true }
                else -> false
            }
        },
        printContent = {
            val controller by simulation.state.collectAsStateWithLifecycle()
            val scenario by simulation.scenario.collectAsStateWithLifecycle()
            var expanded by remember { mutableStateOf(false) }
            val stepBatch: @Composable () -> Unit = {
                Button({ simulation.step(model) }, enabled = !busy && controller.started && !controller.paused &&
                    !controller.completed && !controller.awaitingBatch && job.phase == JobPhase.WORKING) {
                    Text(stringResource(R.string.step_simulation))
                }
            }
            Column {
                if (job.identity == null) StockPageHeader(stringResource(R.string.stock_files), back, height = 104.dp, titleWeight = FontWeight.Normal)
                SharedPrintWorkspace(
                    state, consumePrintRequest, import, remove, cancel, model, home = home, rename = rename, removeAll = removeAll,
                    connect = { action -> if (machiningMode) action() else simConnect(action) },
                    connectionsAllowed = activeRoutes.isEmpty() && (!machiningMode || machining?.idle == true),
                    banner = {
                        if (machiningMode && job.phase == JobPhase.WORKING) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.simulated_batches, controller.acceptedBatches), Modifier.weight(1f))
                                val head = machining?.head?.deviceId
                                if (head != null && head in cncHeads) {
                                    OutlinedButton({ simulation.spindle(model, head) }, enabled = !busy && controller.started && !controller.paused) {
                                        Text(stringResource(R.string.simulate_job_spindle))
                                    }
                                }
                                stepBatch()
                            }
                        } else Text(stringResource(if (machiningMode) R.string.simulated_machining_banner else R.string.simulated_print_banner),
                            Modifier.padding(horizontal = 24.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.primary)
                    },
                    idleControls = {
                        if (!machiningMode) FlowRow(Modifier.padding(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box {
                                OutlinedButton(onClick = { expanded = true }, enabled = !busy) { Text(scenario.name.replace('_', ' ')) }
                                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                                    JobScenario.entries.forEach { entry ->
                                        DropdownMenuItem(text = { Text(entry.name.replace('_', ' ')) },
                                            onClick = { expanded = false; simulation.scenario(model, entry) })
                                    }
                                }
                            }
                        }
                    },
                    progressDetails = {
                        if (!machiningMode) {
                            val liveJob by model.state.collectAsStateWithLifecycle()
                            Text(stringResource(R.string.simulated_execution_help))
                            Text(stringResource(R.string.simulated_served, liveJob.servedThroughLine?.toString() ?: "—"))
                            Text(stringResource(R.string.simulated_consumed, liveJob.consumedLines?.toString() ?: "—"))
                            Text(stringResource(R.string.simulated_batches, controller.acceptedBatches))
                        }
                        controller.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    },
                    batchControl = { if (!machiningMode) stepBatch() },
                    recoveryFixtures = {
                        OutlinedButton({ simulation.powerLoss(model) }, enabled = !busy && job.connected && !controller.awaitingBatch && job.phase in setOf(JobPhase.WORKING, JobPhase.PAUSED)) {
                            Text(stringResource(R.string.simulated_power_loss))
                        }
                    },
                    reports = {
                        SimulationReports(enabled = !busy && job.connected && !controller.awaitingBatch &&
                            job.phase !in setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.UNKNOWN),
                            report = { simulation.issue(model, it) }, runoutEnabled = job.phase == JobPhase.WORKING,
                            runout = { simulation.runout(model) })
                    },
                    refillFixtures = { guide, enabled, paused ->
                        val nozzle = guide.nozzle
                        OutlinedButton({ simulation.activeNozzleAtTarget(model) }, enabled = enabled && paused && nozzle.targetTemperature > 0) {
                            Text(stringResource(R.string.simulate_active_nozzle_at_target))
                        }
                        if (guide.step == FilamentRefillStep.REMOVE) {
                            OutlinedButton({ simulation.filamentPresence(model, false) }, enabled = enabled && paused) {
                                Text(stringResource(R.string.simulate_filament_removed))
                            }
                        }
                        if (guide.step == FilamentRefillStep.INSERT) {
                            OutlinedButton({ simulation.filamentPresence(model, true) }, enabled = enabled && paused) {
                                Text(stringResource(R.string.fdm_setup_filament_fixture))
                            }
                        }
                        if (controller.runoutLatched) {
                            OutlinedButton({ simulation.checkRunout(model) }, enabled = enabled && paused && nozzle.filamentStatus == 0) {
                                Text(stringResource(R.string.simulate_runout_check))
                            }
                        }
                        Text(stringResource(R.string.filament_sensor_simulation_help))
                    },
                )
            }
        },
    )
}

@Composable
private fun SimulationReports(enabled: Boolean, report: (Int) -> Unit, runoutEnabled: Boolean, runout: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled) { Text(stringResource(R.string.simulate_controller_report)) }
        DropdownMenu(expanded && enabled, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.simulate_filament_runout)) }, enabled = runoutEnabled,
                onClick = { expanded = false; runout() })
            listOf(3 to R.string.report_filament_runout, 16 to R.string.report_door_open,
                22 to R.string.report_fault_stop_begin, 20 to R.string.report_fault_stop_complete,
                11 to R.string.report_stop_failure, 8 to R.string.report_emergency_stop,
                255 to R.string.report_unknown).forEach { (code, label) ->
                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { expanded = false; report(code) })
            }
        }
    }
}
