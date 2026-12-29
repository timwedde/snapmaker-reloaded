package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.payload

enum class Extruder(val wireValue: Int) { LEFT(0), RIGHT(1) }
enum class FdmFan(val wireValue: Int) { LEFT_MODULE(0), RIGHT_MODULE(1), NOZZLE(2) }
enum class ExtrusionOrder(val wireValue: Int) { EXTRUDE_THEN_RETRACT(0), RETRACT_THEN_EXTRUDE(1) }

/** Whole units are intentional: the supplied extrusion handler divides int32 by 1000 as integer arithmetic. */
data class ExtrusionStep(val lengthMm: Int, val speedMmPerMinute: Int)

/** A400 module/toolhead_fdm.cpp. Module selection/availability and physical safety belong to the owner. */
object FdmCommands {
    fun temperature(moduleKey: Int, extruder: Extruder, celsius: Int): ControllerCommand<Unit> =
        command(0x10, 2, payload { u8(moduleKey); u8(extruder.wireValue); i16(celsius) })
    fun filamentDetection(moduleKey: Int, extruder: Extruder, enabled: Boolean): ControllerCommand<Unit> =
        command(0x10, 4, payload { u8(moduleKey); u8(extruder.wireValue); u8(if (enabled) 0 else 1) })
    fun selectExtruder(moduleKey: Int, extruder: Extruder): ControllerCommand<Unit> =
        ControllerCommand(0x10, 5, payload { u8(moduleKey); u8(extruder.wireValue) }, resultCompletion(0x10, 0x0b))
    fun fan(moduleKey: Int, fan: FdmFan, speed: Int): ControllerCommand<Unit> =
        command(0x10, 6, payload { u8(moduleKey); u8(fan.wireValue); u8(speed) })
    /** Absolute right-nozzle RAM offset; ACK does not prove module persistence.
     * One axis per request avoids the native batch handler's partial-write ambiguity.
     * Native float comparisons can reject nominal range endpoints.
     */
    fun rightNozzleOffset(moduleKey: Int, axis: MotionAxis, offset: FixedPoint): ControllerCommand<Unit> {
        val range = when (axis) {
            MotionAxis.X -> 24200..27800
            MotionAxis.Y -> -1800..1800
            MotionAxis.Z -> -2700..-300
            else -> throw IllegalArgumentException("Nozzle offsets support XYZ only")
        }
        require(offset.milliunits in range)
        return command(0x10, 7, payload { u8(moduleKey); u8(1); u8(1); u8(axis.wireValue); fixed(offset) })
    }
    /** Uses the active extruder; it does not contain an extruder index. */
    fun extrude(moduleKey: Int, order: ExtrusionOrder, extrusion: ExtrusionStep, retraction: ExtrusionStep): ControllerCommand<Unit> =
        ControllerCommand(0x10, 9, payload {
            u8(moduleKey); u8(order.wireValue)
            fixed(FixedPoint.wholeUnits(extrusion.lengthMm)); fixed(FixedPoint.wholeUnits(extrusion.speedMmPerMinute))
            fixed(FixedPoint.wholeUnits(retraction.lengthMm)); fixed(FixedPoint.wholeUnits(retraction.speedMmPerMinute))
        }, resultCompletion(0x10, 0x0c))
}
