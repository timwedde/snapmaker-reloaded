package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.controller.AxisPosition
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.controller.MotionAxis.*
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.protocol.MachineDimensions
import kotlin.math.max
import kotlin.math.min

internal enum class RotaryContact { X1, X2, Y_END, Z_TOP, B_ANGLE, DONE }

/** A400CNCOriginAssistantViewModel. Approach positions are expressed in the machine frame.
 * Translate them into the verified work frame to avoid changing systems between contacts. */
internal data class RotaryGeometry(val diameter: Double, val length: Double, val shank: Double, val tool: Double) {
    fun fits(size: MachineDimensions): Boolean =
        listOf(diameter, length, shank, tool).all { it.isFinite() && it >= 0.001 } &&
            diameter + shank + 5.0 < size.length(X) / 2 &&
            length <= size.length(Y) - 180 && length > shank &&
            105 + diameter / 2 + tool + 10 <= size.length(Z) - 10

    fun approach(contact: RotaryContact, size: MachineDimensions, current: CoordinateInfo): List<List<AxisPosition>> {
        require(fits(size) && current.homed && current.validFrame() && current.coordinateSystem == 1)
        val center = size.length(X) / 2
        val y = size.length(Y)
        val clearance = max(current.machinePosition(Z), size.length(Z) - 10)
        fun point(axis: MotionAxis, machine: Double) = AxisPosition(axis, FixedPoint.fromUnits(machine + current.shift(axis)))
        fun z(machine: Double) = listOf(point(Z, machine))
        val lift = z(clearance)
        val legs = when (contact) {
            RotaryContact.X1 -> listOf(lift,
                listOf(point(X, center - diameter - shank - 5), point(Y, min(y - 170, (y - length) / 2)), point(B, 0.0)),
                z(105 + tool))
            RotaryContact.X2 -> listOf(lift,
                listOf(point(X, center + diameter + shank + 5), point(B, 180.0)),
                z(current.machinePosition(Z)))
            RotaryContact.Y_END -> listOf(lift, listOf(point(X, -current.shift(X)), point(Y, y - 180 - length)),
                z(105 + diameter / 2 + tool / 2))
            RotaryContact.Z_TOP -> listOf(lift, listOf(point(X, -current.shift(X)), point(Y, shank - current.shift(Y))),
                z(105 + diameter / 2 + tool + 10))
            RotaryContact.B_ANGLE, RotaryContact.DONE -> listOf(z(min(size.length(Z), current.machinePosition(Z) + 50)))
        }
        legs.forEach { validateMotion(current, it, true, size) }
        return legs
    }

    fun origin(contact: RotaryContact, current: CoordinateInfo, firstX: Double?): AxisPosition {
        val (axis, value) = when (contact) {
            RotaryContact.X2 -> {
                val span = current.machinePosition(X) - checkNotNull(firstX)
                require(span > shank) { "Check opposite shank contacts" }
                X to span / 2
            }
            RotaryContact.Y_END -> Y to -shank / 2
            RotaryContact.Z_TOP -> Z to diameter / 2
            RotaryContact.B_ANGLE -> B to 0.0
            else -> error("No origin at this step")
        }
        return AxisPosition(axis, FixedPoint.fromUnits(value))
    }
}
