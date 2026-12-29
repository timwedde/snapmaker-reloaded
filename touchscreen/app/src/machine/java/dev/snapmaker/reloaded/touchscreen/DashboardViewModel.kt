package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.snapmaker.reloaded.machine.DashboardState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Overview and diagnostics observe the service connection; Activity lifecycle never owns UART. */
@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModel(application: Application) : AndroidViewModel(application) {
    private val connection = (application as ArtisanApplication).machineConnection
    val state = connection.flatMapLatest { it?.state ?: flowOf(DashboardState()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, DashboardState())
    val trace = connection.flatMapLatest { it?.trace ?: flowOf(TraceState()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, TraceState())
    val connectionAvailable = MutableStateFlow(true).asStateFlow()
    val selectedProfile = MutableStateFlow(0).asStateFlow()
    fun selectProfile(index: Int) { require(index == 0) }
    fun connect() { connection.value?.connect() }
    fun disconnect() { connection.value?.disconnect() }
    suspend fun disconnectAndWait() = Unit // Workflow handoff retains the service connection.
    fun refresh() { connection.value?.refresh() }
    fun record(enabled: Boolean) { connection.value?.record(enabled) }
    fun exportTrace() {
        val owner = connection.value ?: return
        if (owner.connected) { owner.traceMessage("Disconnect the machine before exporting the current trace"); return }
        val source = owner.trace.value.file ?: return
        viewModelScope.launch {
            try {
                val target = exportTraceFile(getApplication(), source)
                owner.traceMessage("Trace exported to $target")
            } catch (failure: Exception) { ensureActive(); owner.traceMessage(failure.message ?: "Trace export failed") }
        }
    }
}
