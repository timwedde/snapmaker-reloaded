package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.FdmStatus
import dev.snapmaker.reloaded.protocol.ExtruderInfo

/**
 * Idle manual-control recipes and readiness, based on the stock A400 filament page.
 * The caller must enforce machine IDLE, fresh module status and exclusive operation ownership.
 * Commands move the active motor; readiness neither selects a nozzle nor verifies filament passage.
 * Paused-print refill has a separate workflow. See docs/CONTROLS_AND_ACCESSORIES.md.
 */
object IdleFilamentControls {
    const val DEFAULT_TEMPERATURE = 200

    fun load(moduleKey: Int): ControllerCommand<Unit> = FdmCommands.extrude(
        moduleKey, ExtrusionOrder.EXTRUDE_THEN_RETRACT, ExtrusionStep(90, 240), ExtrusionStep(0, 0),
    )

    fun unload(moduleKey: Int): ControllerCommand<Unit> = FdmCommands.extrude(
        moduleKey, ExtrusionOrder.EXTRUDE_THEN_RETRACT, ExtrusionStep(10, 300), ExtrusionStep(100, 300),
    )

    fun recognized(nozzle: ExtruderInfo) = nozzle.nozzleType != 0xff && nozzle.nozzleDiameter > 0.0

    /** Stock target ±3°C gate plus the supplied controller's 170°C cold-extrusion floor. */
    fun canExtrude(status: FdmStatus, extruder: Extruder): Boolean {
        if (status.status != 2) return false
        val active = status.extruders.filter { it.activeStatus == 1 }.singleOrNull() ?: return false
        if (active.index != extruder.wireValue || !recognized(active)) return false
        val current = active.currentTemperature
        val target = active.targetTemperature
        return current.isFinite() && target.isFinite() && target > 0 && current >= 170 &&
            current >= target - 3 && current <= target + 3
    }
}
