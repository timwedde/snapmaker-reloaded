package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.protocol.CoordinateInfo

private fun validAxisList(values: List<AxisValue>): Boolean {
    var seen = 0
    for (i in values.indices) {
        val v = values[i]
        if (!v.value.isFinite() || v.axis !in 0..4) return false
        val bit = 1 shl v.axis
        if ((seen and bit) != 0) return false
        seen = seen or bit
    }
    return (seen and 0b111) == 0b111
}

/** Report shape/frame only. Home/tool offsets and native soft limits are not inferred here. */
fun CoordinateInfo.hasMachineXyz(): Boolean =
    coordinateSystem == 0 && validAxisList(coordinates) && validAxisList(originOffsets)

/** Stock FDM readout: Work is logical position; Machine subtracts the reported origin shift. */
fun CoordinateInfo.controlDisplayPosition(axis: MotionAxis, machine: Boolean): Double? {
    if (!hasMachineXyz()) return null
    val logical = axisValueOrNull(coordinates, axis.wireValue) ?: return null
    return if (machine) logical - (axisValueOrNull(originOffsets, axis.wireValue) ?: return null) else logical
}

internal fun axisValueOrNull(values: List<AxisValue>, axis: Int): Double? {
    for (i in values.indices) {
        val entry = values[i]
        if (entry.axis == axis) return entry.value
    }
    return null
}

internal fun CoordinateInfo.fixedAxis(axis: MotionAxis): FixedPoint =
    FixedPoint.fromUnits(checkNotNull(axisValueOrNull(coordinates, axis.wireValue)))

internal fun CoordinateInfo.sameOriginOffsets(other: CoordinateInfo): Boolean {
    if (originOffsets.size != other.originOffsets.size) return false
    for (i in originOffsets.indices) {
        val entry = originOffsets[i]
        if (axisValueOrNull(other.originOffsets, entry.axis) != entry.value) return false
    }
    return true
}

internal fun CoordinateInfo.sameMachineFrame(other: CoordinateInfo): Boolean =
    offsetAligned == other.offsetAligned && sameOriginOffsets(other)
