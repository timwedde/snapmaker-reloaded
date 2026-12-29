package dev.snapmaker.reloaded.touchscreen

import androidx.compose.runtime.Immutable
import dev.snapmaker.reloaded.machine.EmergencyObservation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One process-local emergency episode; navigation never implies physical release or recovery. */
@Immutable
data class EmergencyNotice(val observation: EmergencyObservation? = null, val request: Long = 0)

class EmergencyPresentation {
    private val mutableState = MutableStateFlow(EmergencyNotice())
    val state = mutableState.asStateFlow()
    private var requests = 0L

    @Synchronized fun observe(observation: EmergencyObservation?) {
        if (observation == null) return
        val previous = state.value
        // A mode/issue observation cannot overwrite an actual button report.
        if (previous.observation == null || observation.pressed != null)
            mutableState.value = previous.copy(observation = observation)
    }
    @Synchronized fun updateExisting(observation: EmergencyObservation) {
        if (state.value.observation != null && observation.pressed != null)
            mutableState.value = state.value.copy(observation = observation)
    }
    @Synchronized fun requestRecovery() {
        val current = state.value
        val observation = current.observation ?: return
        if (observation.pressed == true || current.request != 0L) return
        mutableState.value = current.copy(request = ++requests)
    }
    @Synchronized fun verified() { mutableState.value = EmergencyNotice() }
}
