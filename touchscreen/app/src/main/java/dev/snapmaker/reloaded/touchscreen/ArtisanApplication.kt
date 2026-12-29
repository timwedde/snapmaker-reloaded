package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import dev.snapmaker.reloaded.touchscreen.settings.SettingsLogs
import dev.snapmaker.reloaded.touchscreen.settings.observe
import kotlinx.coroutines.*

/** Process-scoped admission shared by the dashboard and retained workflow service. */
class ArtisanApplication : Application() {
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val sounds by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { StockSounds(this) }

    var closeDiagnostics: (suspend () -> Unit)? = null
    val machineConnection = kotlinx.coroutines.flow.MutableStateFlow<MachineConnection?>(null)
    internal val settingsLogs by lazy { SettingsLogs(cacheDir.toPath()) }

    override fun onCreate() {
        super.onCreate()
        appScope.launch { settingsLogs.observe(machineConnection) }
    }

    val controllerAccess = ControllerAccess()
    val artifactMutation = kotlinx.coroutines.sync.Mutex()
    val jobImporter by lazy { dev.snapmaker.reloaded.touchscreen.jobs.JobImporter(filesDir.toPath().resolve("jobs")) }
    val emergency = EmergencyPresentation()
}
