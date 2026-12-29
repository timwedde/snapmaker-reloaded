package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import android.content.*
import android.os.IBinder
import dev.snapmaker.reloaded.touchscreen.jobs.SimulatedPrintService
import dev.snapmaker.reloaded.simulator.SimulatedController
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.snapmaker.reloaded.machine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.nio.file.Files
import java.util.UUID

/** One service binding for the dashboard, home and all workflows. */
@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableService = MutableStateFlow<SimulatedPrintService?>(null)
    val service = mutableService.asStateFlow()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            mutableService.value = (binder as SimulatedPrintService.LocalBinder).service
        }
        override fun onServiceDisconnected(name: ComponentName) { mutableService.value = null }
        override fun onBindingDied(name: ComponentName) { mutableService.value = null }
        override fun onNullBinding(name: ComponentName) { mutableService.value = null }
    }
    private val bound = application.bindService(Intent(application, SimulatedPrintService::class.java), connection, Context.BIND_AUTO_CREATE)

    private val controllerAccess = (application as ArtisanApplication).controllerAccess
    val connectionAvailable = controllerAccess.available
    private val selection = MutableStateFlow(0)
    val selectedProfile = selection.asStateFlow()
    private val traceState = MutableStateFlow(TraceState())
    val trace = traceState.asStateFlow()
    private fun traced(open: () -> ByteTransport): ByteTransport {
        if (!traceState.value.enabled) return open()
        val directory = getApplication<Application>().filesDir.toPath().resolve("traces")
        Files.createDirectories(directory)
        val file = directory.resolve("sacp-${UUID.randomUUID()}.trace")
        traceState.value = traceState.value.copy(file = file, message = null)
        return TracedTransport.open(file, TraceSource.SIMULATOR, open)
    }

    private val session = MachineSession(viewModelScope + EmergencyObserver {
        (application as ArtisanApplication).emergency.observe(it)
    }, { controllerAccess.open {
        val scenario = checkNotNull(Connections.profiles[selection.value].scenario)
        traced { SimulatedController(scenario) }
    } })
    val state = service.flatMapLatest { owner ->
        if (owner == null) session.state else combine(session.state, owner.connection.state) { diagnostics, machining ->
            if (machining.connection == ConnectionState.DISCONNECTED) diagnostics else {
                if (machining.connection == ConnectionState.CONNECTED) selection.value = owner.profileIndex
                machining
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, DashboardState())
    private val closeDiagnostics: suspend () -> Unit = { session.disconnect() }

    init { (application as ArtisanApplication).closeDiagnostics = closeDiagnostics }

    override fun onCleared() {
        val app = getApplication<ArtisanApplication>()
        if (bound) app.unbindService(connection)
        if (app.closeDiagnostics === closeDiagnostics) app.closeDiagnostics = null
    }


    fun selectProfile(index: Int) {
        require(index in Connections.profiles.indices)
        if (state.value.connection in setOf(ConnectionState.DISCONNECTED, ConnectionState.ERROR)) selection.value = index
    }
    fun record(enabled: Boolean) {
        if (state.value.connection in setOf(ConnectionState.DISCONNECTED, ConnectionState.ERROR)) {
            traceState.value = traceState.value.copy(enabled = enabled)
        }
    }
    fun connect() {
        val index = selection.value
        viewModelScope.launch {
            val owner = service.filterNotNull().first()
            if (owner.connection.state.value.connection == ConnectionState.ERROR) owner.disconnectMachining()
            if (Connections.profiles[index].head == null) session.connect()
            else {
                session.disconnect()
                owner.connectMachining(index, ::traced)
            }
        }
    }
    fun disconnect() { viewModelScope.launch { disconnectAndWait() } }
    suspend fun disconnectAndWait() {
        session.disconnect()
        service.value?.takeIf { it.connection.state.value.connection != ConnectionState.DISCONNECTED }?.disconnectMachining()
    }
    fun refresh() {
        session.refresh()
        service.value?.connection?.refresh()
    }

    fun exportTrace() {
        if (traceState.value.exporting) return
        val file = traceState.value.file ?: return
        traceState.value = traceState.value.copy(exporting = true, message = null)
        viewModelScope.launch {
            try {
                disconnectAndWait() // joins the writer before exporting its file
                check(service.value?.connection?.connected != true) { "Close the machining job before exporting" }
                val destination = exportTraceFile(getApplication(), file)
                traceState.value = traceState.value.copy(message = "Trace exported to $destination")
            } catch (failure: Exception) {
                ensureActive()
                traceState.value = traceState.value.copy(message = failure.message ?: "Trace export failed")
            } finally { traceState.value = traceState.value.copy(exporting = false) }
        }
    }
}
