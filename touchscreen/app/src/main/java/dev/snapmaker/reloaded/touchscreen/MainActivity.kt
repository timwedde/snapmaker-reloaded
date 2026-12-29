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
import androidx.compose.runtime.saveable.SaveableStateHolder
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
            ArtisanTheme {
                LaunchedEffect(Unit) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        (application as ArtisanApplication).sounds
                    }
                }
                AppShell()
            }
        }
    }

    @Composable
    private fun AppShell() {
        val workType by model.state.collectProjectedWithLifecycle {
            when (it.snapshot?.modules?.activeHead()?.deviceId) {
                in cncHeads -> WorkType.CNC
                in laserHeads -> WorkType.LASER
                else -> WorkType.FDM
            }
        }
        val settings = remember { AndroidSettingsOwner(applicationContext) }
        val luban = rememberLuban()
        val pages = rememberSaveableStateHolder()
        var page by rememberSaveable { mutableStateOf(AppPage.HOME) }
        var section by rememberSaveable { mutableStateOf(SettingsSection.WIFI) }
        var assistanceRoute by rememberSaveable { mutableStateOf("hotendReplacement") }
        var guideFromHome by rememberSaveable { mutableStateOf(false) }
        var importing by rememberSaveable { mutableStateOf(false) }
        val navigate: (AppPage) -> Unit = { page = it }
        val emergency = (application as ArtisanApplication).emergency

        CompositionLocalProvider(LocalManagedConnection provides !Connections.simulated, LocalWorkType provides workType) {
            Startup(emergency) {
                if (page != AppPage.FILES) ConsumePendingPrint()
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                    HomePage(page == AppPage.HOME, pages, settings, luban, importing, navigate,
                        openSettings = { section = it; page = AppPage.SETTINGS },
                        openSetup = { guideFromHome = true; assistanceRoute = it; page = AppPage.ASSISTANCE })
                    if (page != AppPage.HOME) pages.SaveableStateProvider(page) {
                        when (page) {
                            AppPage.OVERVIEW -> OverviewPage(model) { page = AppPage.SETTINGS }
                            AppPage.MACHINE_INFORMATION -> MachineInformationPage(model,
                                (application as ArtisanApplication).machineConnection.collectAsStateWithLifecycle().value) {
                                page = AppPage.SETTINGS
                            }
                            AppPage.DIAGNOSTICS -> DiagnosticsPage(model) { page = AppPage.SETTINGS }
                            AppPage.SETTINGS -> SettingsPage(settings, luban, section, { section = it }, navigate) {
                                assistanceRoute = it
                                page = AppPage.ASSISTANCE
                            }
                            else -> FilesPage(page, assistanceRoute, import = { importing = true },
                                back = {
                                    page = if (page == AppPage.ASSISTANCE && !guideFromHome) AppPage.SETTINGS else AppPage.HOME
                                    guideFromHome = false
                                }, home = { guideFromHome = false; page = AppPage.HOME })
                        }
                    }
                }
                Overlays(luban, emergency, importing,
                    recover = { importing = false; assistanceRoute = "emergency"; page = AppPage.ASSISTANCE },
                    back = { importing = false; page = AppPage.HOME }, imported = { importing = false })
            }
        }
    }

    @Composable
    private fun ConsumePendingPrint() {
        val pending by files.state.collectProjectedWithLifecycle { it.pendingPrint }
        LaunchedEffect(pending) { if (pending != null) files.consumePrintRequest() }
    }

    @Composable
    private fun HomePage(active: Boolean, pages: SaveableStateHolder, settings: AndroidSettingsOwner,
        luban: LubanOwner?, importing: Boolean, navigate: (AppPage) -> Unit,
        openSettings: (SettingsSection) -> Unit, openSetup: (String) -> Unit) {
        val welcome = remember { getSharedPreferences("welcome", MODE_PRIVATE) }
        var firstUse by remember { mutableStateOf(!Connections.simulated && !welcome.getBoolean("complete", false)) }
        var offered by rememberSaveable { mutableStateOf<String?>(null) }
        val job = if (active) rememberHomeJob() else null
        val allowed = active && !importing && (application as ArtisanApplication).emergency.state
            .collectProjectedWithLifecycle { it.observation == null && it.request == 0L }.value
        val idle = allowed && job?.availableForSetup() == true &&
            luban?.server?.state?.collectProjectedWithLifecycle { it.client != null }?.value != true &&
            luban?.server?.approvals?.request?.collectProjectedWithLifecycle { it != null }?.value != true
        val target = if (active) model.state.collectProjectedWithLifecycle { it.idleGuide() }.value else null
        val offer = !Connections.simulated && idle && !firstUse && target != null && target.key != offered
        fun openGuide(guide: HomeGuide) {
            if (model.state.value.idleGuide()?.key != guide.key || job == null ||
                job.owner.busy.value || job.owner.hasRecord.value || job.owner.recoveryMode.value) return
            offered = guide.key
            openSetup("machiningSetup")
        }

        if (active) pages.SaveableStateProvider(AppPage.HOME) {
            if (firstUse) {
                // Restored and remote jobs take precedence over first-use guidance.
                val busy = job?.owner?.busy?.collectAsStateWithLifecycle()?.value
                val retained = job?.owner?.hasRecord?.collectAsStateWithLifecycle()?.value
                when {
                    retained == true -> LaunchedEffect(Unit) { firstUse = false }
                    busy == false -> ArtisanWelcome(settings) { guide ->
                        welcome.edit { putBoolean("complete", true) }
                        firstUse = false
                        offered = target?.key
                        if (guide && target != null && idle) openGuide(target)
                    }
                    else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            } else {
                val name by settings.state.collectProjectedWithLifecycle { it.machineName }
                val headId by model.state.collectProjectedWithLifecycle { it.snapshot?.modules?.activeHead()?.deviceId }
                val jobs = if (job?.state?.identity != null) files.state.collectProjectedWithLifecycle { it.jobs }.value
                    else emptyList()
                HomeScreen(name, luban, jobs, headId, job, allowed,
                    control = { navigate(AppPage.CONTROL) }, calibration = { navigate(AppPage.CALIBRATION) },
                    settings = { openSettings(SettingsSection.WIFI) }, about = { openSettings(SettingsSection.ABOUT) },
                    start = { navigate(AppPage.FILES) }, assistance = { openSettings(SettingsSection.MODULES) })
            }
        }
        if (offer) key(target.key) {
            HomeGuidePrompt(target, dismiss = { offered = target.key }, open = { openGuide(target) })
        }
        // Keep dismissal tied to the laser identity across page changes.
        LaserUnlockPrompt(model, allowed = idle && !firstUse && !offer)
    }

    @Composable
    private fun FilesPage(page: AppPage, assistanceRoute: String, import: () -> Unit, back: () -> Unit, home: () -> Unit) {
        val library by files.state.collectAsStateWithLifecycle()
        val request by (application as ArtisanApplication).emergency.state.collectProjectedWithLifecycle { it.request }
        PrintWorkspace(library, consumePrintRequest = files::consumePrintRequest,
            import = import, beforeSimulation = model::disconnectAndWait,
            remove = files::remove, cancel = files::cancel, rename = files::rename, removeAll = files::removeAll,
            back = back, home = home, requestedRoute = if (page == AppPage.ASSISTANCE) assistanceRoute else null,
            section = when (page) {
                AppPage.CONTROL -> WorkspaceSection.CONTROL
                AppPage.CALIBRATION -> WorkspaceSection.CALIBRATION
                AppPage.ASSISTANCE -> WorkspaceSection.ASSISTANCE
                else -> WorkspaceSection.FILES
            }, emergencyRequest = request)
    }

    @Composable
    private fun Overlays(luban: LubanOwner?, emergency: EmergencyPresentation, importing: Boolean,
        recover: () -> Unit, back: () -> Unit, imported: () -> Unit) {
        val notice by emergency.state.collectAsStateWithLifecycle()
        LaunchedEffect(notice.request) { if (notice.request != 0L) recover() }
        luban?.let { LubanDialogs(it, showDialogs = notice.observation == null && notice.request == 0L && !importing) }
        EmergencyStopAlarm(notice.observation?.pressed == true)
        if (notice.observation != null && notice.request == 0L) {
            EmergencyNoticeDialog(notice.observation?.pressed, emergency::requestRecovery)
        } else if (notice.observation == null && importing) {
            ImportPicker(files, back = back, dismiss = imported)
        }
    }

    @Composable
    private fun Startup(emergency: EmergencyPresentation, content: @Composable () -> Unit) {
        val recovery = machineStartup()
        content()
        val showAlerts by emergency.state.collectProjectedWithLifecycle { it.observation == null }
        if (showAlerts) ControllerAlertsObserver(model, recovery)
    }

    override fun onStop() {
        // Only the diagnostic connection follows the Activity. The foreground print
        // service retains its own connection until the workflow explicitly closes.
        if (Connections.simulated) model.disconnect()
        super.onStop()
    }
}

@Composable
private fun SettingsPage(settings: AndroidSettingsOwner, luban: LubanOwner?, section: SettingsSection,
    selectSection: (SettingsSection) -> Unit, navigate: (AppPage) -> Unit, assistance: (String) -> Unit) {
    SettingsPanel(settings, luban, back = { navigate(AppPage.HOME) },
        tools = { if (it == "machineInformation") navigate(AppPage.MACHINE_INFORMATION) else assistance(it) },
        overview = { navigate(AppPage.OVERVIEW) }, diagnostics = { navigate(AppPage.DIAGNOSTICS) },
        section = section, selectSection = selectSection, remote = { luban?.let { LubanPanel(it) } })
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
