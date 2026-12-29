package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.protocol.ExtruderInfo

enum class FilamentRefillStep { HEATING, REMOVE, INSERT, READY, COMPLETE }

data class FilamentRefillGuidance(val moduleKey: Int, val nozzle: ExtruderInfo,
    val step: FilamentRefillStep, val extruderCount: Int = 2) {
    val warm get() = nozzle.targetTemperature > 0 &&
        nozzle.currentTemperature >= maxOf(170.0, nozzle.targetTemperature - 5)
    val canLoad get() = warm && nozzle.filamentStatus == 0 &&
        step in setOf(FilamentRefillStep.READY, FilamentRefillStep.COMPLETE)
}

fun advanceFilamentGuidance(guide: FilamentRefillGuidance,
    extruders: List<ExtruderInfo>): FilamentRefillGuidance? {
    val active = extruders.filter { it.activeStatus == 1 }.singleOrNull()
    if (active == null || active.index != guide.nozzle.index) return null
    val current = guide.copy(nozzle = active)
    val step = when (guide.step) {
        FilamentRefillStep.HEATING -> if (!current.warm) FilamentRefillStep.HEATING
            else if (active.filamentStatus == 0) FilamentRefillStep.REMOVE else FilamentRefillStep.INSERT
        FilamentRefillStep.REMOVE -> if (active.filamentStatus == 1) FilamentRefillStep.INSERT else guide.step
        FilamentRefillStep.INSERT -> if (active.filamentStatus == 0) FilamentRefillStep.READY else guide.step
        FilamentRefillStep.READY ->
            if (active.filamentStatus == 1) FilamentRefillStep.INSERT else guide.step
        FilamentRefillStep.COMPLETE -> guide.step
    }
    return current.copy(step = step)
}
