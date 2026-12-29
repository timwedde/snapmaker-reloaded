package dev.snapmaker.reloaded.touchscreen

import android.os.Bundle
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.jobs.LocalWorkType
import dev.snapmaker.reloaded.touchscreen.machining.*
import dev.snapmaker.reloaded.touchscreen.remote.*
import dev.snapmaker.reloaded.touchscreen.settings.*
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.snapmaker.reloaded.touchscreen.jobs.JobLibraryViewModel
import dev.snapmaker.reloaded.touchscreen.jobs.PrintWorkspace
import dev.snapmaker.reloaded.touchscreen.jobs.EmergencyStopAlarm
import dev.snapmaker.reloaded.touchscreen.jobs.ImportPicker
import androidx.activity.viewModels
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelProvider

private enum class AppPage { HOME, FILES, CONTROL, CALIBRATION, SETTINGS, ASSISTANCE, MACHINE_INFORMATION, OVERVIEW, DIAGNOSTICS }

class MainActivity : ComponentActivity() {
    // Use this application's factory, not the globally cached AndroidViewModelFactory.
    private val files: JobLibraryViewModel by viewModels { ViewModelProvider.AndroidViewModelFactory(application) }
    private val model: DashboardViewModel by viewModels { ViewModelProvider.AndroidViewModelFactory(application) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContent {
            val headId by model.state.collectProjectedWithLifecycle { it.snapshot?.modules?.activeHead()?.deviceId }
            val workType = when (headId) {
                in cncHeads -> WorkType.CNC
                in laserHeads -> WorkType.LASER
                else -> WorkType.FDM
            }
            CompositionLocalProvider(LocalManagedConnection provides !Connections.simulated,
                LocalWorkType provides workType) { ArtisanTheme {
                LaunchedEffect(Unit) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        (application as? ArtisanApplication)?.sounds
                    }
                }
                val flameRecovery = machineStartup()
                val settingsOwner = remember { AndroidSettingsOwner(applicationContext) }
                val luban = rememberLuban()
                var page by rememberSaveable { mutableStateOf(AppPage.HOME) }
                val welcome = remember { getSharedPreferences("welcome", MODE_PRIVATE) }
                var firstUse by remember { mutableStateOf(!Connections.simulated && !welcome.getBoolean("complete", false)) }
                var guideFromHome by rememberSaveable { mutableStateOf(false) }
                var offered by rememberSaveable { mutableStateOf<String?>(null) }
                val target = model.state.collectProjectedWithLifecycle { it.idleGuide() }.value
                val pages = rememberSaveableStateHolder()
                var settingsSection by rememberSaveable { mutableStateOf(SettingsSection.WIFI) }
                var assistanceRoute by rememberSaveable { mutableStateOf("hotendReplacement") }
                var importing by rememberSaveable { mutableStateOf(false) }
                val libraryState by files.state.collectAsStateWithLifecycle()
                LaunchedEffect(page, libraryState.pendingPrint) {
                    if (page != AppPage.FILES && libraryState.pendingPrint != null) files.consumePrintRequest()
                }
                val emergencyPresentation = (application as ArtisanApplication).emergency
                val emergency by emergencyPresentation.state.collectAsStateWithLifecycle()
                LaunchedEffect(emergency.request) {
                    if (emergency.request != 0L) { importing = false; assistanceRoute = "emergency"; page = AppPage.ASSISTANCE }
                }
                val homeAllowed = page == AppPage.HOME && !importing && emergency.observation == null && emergency.request == 0L
                val homeJob = if (page == AppPage.HOME) rememberHomeJob() else null
                val remote = luban?.server?.state?.collectProjectedWithLifecycle { it.client }?.value
                val approval = luban?.server?.approvals?.request?.collectAsStateWithLifecycle()?.value
                val idleHome = homeAllowed && remote == null && approval == null && homeJob?.availableForSetup() == true
                val offerSetup = !Connections.simulated && idleHome && !firstUse && target != null && target.key != offered
                fun openGuide(guide: HomeGuide) {
                    if (model.state.value.idleGuide()?.key != guide.key || homeJob == null ||
                        homeJob.owner.busy.value || homeJob.owner.hasRecord.value || homeJob.owner.recoveryMode.value) return
                    offered = guide.key
                    guideFromHome = true
                    assistanceRoute = guide.route
                    page = AppPage.ASSISTANCE
                }
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f)) {
                            pages.SaveableStateProvider(page) {
                                when (page) {
                                    AppPage.HOME -> if (firstUse) {
                                        // Restored and remote jobs take precedence over first-use guidance.
                                        val job = homeJob
                                        val busy = job?.owner?.busy?.collectAsStateWithLifecycle()?.value
                                        val retained = job?.owner?.hasRecord?.collectAsStateWithLifecycle()?.value
                                        when {
                                            retained == true -> LaunchedEffect(Unit) { firstUse = false }
                                            busy == false -> ArtisanWelcome(settingsOwner) { guide ->
                                                welcome.edit { putBoolean("complete", true) }
                                                firstUse = false
                                                offered = target?.key
                                                if (guide && target != null && idleHome) openGuide(target)
                                            }
                                            else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                                CircularProgressIndicator()
                                            }
                                        }
                                    } else HomeScreen(settingsOwner.state.collectProjectedWithLifecycle { it.machineName }.value, luban, libraryState.jobs, headId, homeJob, homeAllowed,
                                        control = { page = AppPage.CONTROL },
                                        calibration = { page = AppPage.CALIBRATION }, settings = { settingsSection = SettingsSection.WIFI; page = AppPage.SETTINGS },
                                        about = { settingsSection = SettingsSection.ABOUT; page = AppPage.SETTINGS },
                                        start = { page = AppPage.FILES }, assistance = { settingsSection = SettingsSection.MODULES; page = AppPage.SETTINGS })
                                    AppPage.OVERVIEW -> OverviewPage(model) { page = AppPage.SETTINGS }
                                    AppPage.MACHINE_INFORMATION -> MachineInformationPage(model,
                                        (application as ArtisanApplication).machineConnection.collectAsStateWithLifecycle().value) { page = AppPage.SETTINGS }
                                    AppPage.DIAGNOSTICS -> DiagnosticsPage(model) { page = AppPage.SETTINGS }
                                    AppPage.SETTINGS -> SettingsPanel(settingsOwner, luban,
                                        back = { page = AppPage.HOME }, tools = { if (it == "machineInformation") page = AppPage.MACHINE_INFORMATION
                                            else { assistanceRoute = it; page = AppPage.ASSISTANCE } },
                                        overview = { page = AppPage.OVERVIEW }, diagnostics = { page = AppPage.DIAGNOSTICS },
                                        section = settingsSection, selectSection = { settingsSection = it },
                                        remote = { luban?.let { LubanPanel(it) } })
                                    else -> PrintWorkspace(libraryState, consumePrintRequest = files::consumePrintRequest,
                                        import = { importing = true }, beforeSimulation = model::disconnectAndWait,
                                        remove = files::remove, cancel = files::cancel, rename = files::rename, removeAll = files::removeAll,
                                        back = {
                                            page = if (page == AppPage.ASSISTANCE && !guideFromHome) AppPage.SETTINGS else AppPage.HOME
                                            guideFromHome = false
                                        },
                                        home = { guideFromHome = false; page = AppPage.HOME }, requestedRoute = if (page == AppPage.ASSISTANCE) assistanceRoute else null,
                                        section = when (page) {
                                            AppPage.CONTROL -> WorkspaceSection.CONTROL
                                            AppPage.CALIBRATION -> WorkspaceSection.CALIBRATION
                                            AppPage.ASSISTANCE -> WorkspaceSection.ASSISTANCE
                                            else -> WorkspaceSection.FILES
                                        }, emergencyRequest = emergency.request)
                                }
                            }
                        }
                    }
                }
                luban?.let { LubanDialogs(it,
                    showDialogs = emergency.observation == null && emergency.request == 0L && !importing) }
                if (offerSetup && target != null) key(target.key) {
                    HomeGuidePrompt(target, dismiss = { offered = target.key }, open = { openGuide(target) })
                }
                LaserUnlockPrompt(model, allowed = idleHome && !firstUse && !offerSetup)
                EmergencyStopAlarm(emergency.observation?.pressed == true)
                if (emergency.observation != null && emergency.request == 0L) {
                    EmergencyNoticeDialog(emergency.observation?.pressed, emergencyPresentation::requestRecovery)
                } else if (emergency.observation == null) {
                    if (importing) ImportPicker(files, back = { importing = false; page = AppPage.HOME }) { importing = false }
                    ControllerAlertsObserver(model, flameRecovery)
                }
            } }
        }
    }

    override fun onStop() {
        // Only the diagnostic connection follows the Activity. The foreground print
        // service retains its own connection until the workflow explicitly closes.
        if (Connections.simulated) model.disconnect()
        super.onStop()
    }
}

@Composable
private fun OverviewPage(model: DashboardViewModel, back: () -> Unit) {
    val dashboard by model.state.collectAsStateWithLifecycle()
    val profiles = remember { Connections.profiles.map { it.title } }
    Column {
        StockPageHeader(stringResource(R.string.overview), back)
        Dashboard(dashboard, model::connect, model::disconnect,
            simulated = Connections.simulated,
            profiles = profiles,
            selectedProfile = model.selectedProfile.collectAsStateWithLifecycle().value,
            selectProfile = model::selectProfile,
            connectionAvailable = model.connectionAvailable.collectAsStateWithLifecycle().value)
    }
}

@Composable
private fun MachineInformationPage(model: DashboardViewModel, connection: MachineConnection?, back: () -> Unit) {
    val snapshot by model.state.collectProjectedWithLifecycle { it.snapshot }
    MachineInformationScreen(snapshot, connection, back = back)
}

@Composable
private fun DiagnosticsPage(model: DashboardViewModel, back: () -> Unit) {
    val dashboard by model.state.collectAsStateWithLifecycle()
    Column {
        StockPageHeader(stringResource(R.string.diagnostics), back)
        DiagnosticsScreen(dashboard, model.trace.collectAsStateWithLifecycle().value, model::record, model::exportTrace)
    }
}

@Composable
private fun ControllerAlertsObserver(model: DashboardViewModel, recovery: FlameRecovery?) {
    val faults by model.state.collectProjectedWithLifecycle { it.faults }
    ControllerAlerts(faults, recovery)
}
