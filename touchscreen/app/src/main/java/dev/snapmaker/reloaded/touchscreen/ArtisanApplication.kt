package dev.snapmaker.reloaded.touchscreen

import android.app.Application

/** Process-scoped admission shared by the dashboard and retained workflow service. */
class ArtisanApplication : Application() {
    val sounds by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { StockSounds(this) }

    var closeDiagnostics: (suspend () -> Unit)? = null
    val machineConnection = kotlinx.coroutines.flow.MutableStateFlow<MachineConnection?>(null)
    val controllerAccess = ControllerAccess()
    val artifactMutation = kotlinx.coroutines.sync.Mutex()
    val jobImporter by lazy { dev.snapmaker.reloaded.touchscreen.jobs.JobImporter(filesDir.toPath().resolve("jobs")) }
    val emergency = EmergencyPresentation()
}
