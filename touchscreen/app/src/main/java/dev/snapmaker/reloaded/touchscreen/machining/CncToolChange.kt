package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.runtime.Immutable
import dev.snapmaker.reloaded.controller.AxisPosition
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis.Z
import dev.snapmaker.reloaded.controller.MotionAxis.A
import dev.snapmaker.reloaded.protocol.CoordinateInfo

/** Touch both tools to one fixed reference. A400CncManualToolViewModel.applyZOffset
 * assigns the first tool's logical Z at the new contact point, preserving the work origin. */
@Immutable
internal data class CncToolChange(val first: CoordinateInfo) {
    init { require(first.validFrame() && first.homed && first.coordinateSystem == 1) }

    fun retract(maxZ: Double): AxisPosition {
        require(maxZ.isFinite() && maxZ > first.machinePosition(Z) && first.machinePosition(Z) >= 0)
        return AxisPosition(Z, FixedPoint.fromUnits(maxZ + first.shift(Z)))
    }

    fun sameReference(current: CoordinateInfo) = current.validFrame() && current.homed &&
        current.coordinateSystem == first.coordinateSystem && current.originOffsets == first.originOffsets &&
        current.offsetAligned == first.offsetAligned &&
        (xyzb + A).all { it == Z || current.logical(it) == first.logical(it) }

    fun restore(current: CoordinateInfo): AxisPosition {
        check(sameReference(current))
        return AxisPosition(Z, FixedPoint.fromUnits(first.logical(Z)))
    }
}
