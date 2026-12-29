package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.runtime.Immutable
import dev.snapmaker.reloaded.controller.ExtruderZOffset
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@Immutable
data class PrintTuningState(val moduleKey: Int, val extruders: Int,
    val feedrate: List<Int>, val flow: List<Int>, val fdm: FdmStatus, val bed: BedStatus,
    val liveZ: List<ExtruderZOffset>, val filamentDetectionEnabled: Boolean) {
    val nozzleRange get() = 0..(if (extruders == 2) 300 else 275)
}

enum class PrintTelemetry { NOZZLES, BED, FANS }

/** Display projection. The owner serializes updates and keeps command confirmation snapshots separate. */
internal class PrintTelemetryState {
    private val mutableValues = MutableStateFlow<PrintTuningState?>(null)
    val values = mutableValues.asStateFlow()
    private val mutableUnavailable = MutableStateFlow(emptySet<PrintTelemetry>())
    val unavailable = mutableUnavailable.asStateFlow()
    var snapshot: PrintTuningState?
        get() = mutableValues.value
        set(value) {
            mutableValues.value = value
            if (value == null) mutableUnavailable.value = emptySet()
        }

    fun nozzles(reports: List<FdmExtruderReport>) = update(PrintTelemetry.NOZZLES) { values ->
        reports.singleOrNull { it.key == values.moduleKey && it.extruders.size == values.extruders }?.let {
            values.copy(fdm = values.fdm.copy(extruders = it.extruders),
                filamentDetectionEnabled = it.extruders.first().filamentDetectionStatus == 0)
        }
    }
    fun bed(reports: List<BedStatus>) = update(PrintTelemetry.BED) { values ->
        reports.singleOrNull { it.key == values.bed.key }?.let { values.copy(bed = it) }
    }
    fun fans(reports: List<FdmFanReport>) = update(PrintTelemetry.FANS) { values ->
        reports.singleOrNull { it.key == values.moduleKey && it.fans.size == (if (values.extruders == 2) 3 else 2) }?.let {
            values.copy(fdm = values.fdm.copy(fans = it.fans))
        }
    }
    private fun update(kind: PrintTelemetry, merge: (PrintTuningState) -> PrintTuningState?) {
        val current = snapshot ?: return
        val updated = merge(current)
        mutableUnavailable.value = if (updated == null) unavailable.value + kind else unavailable.value - kind
        if (updated != null) mutableValues.value = updated
    }
}
