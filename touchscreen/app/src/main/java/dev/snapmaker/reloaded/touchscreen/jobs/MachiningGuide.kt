package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.jobs.WorkType
import kotlin.math.PI

internal enum class FocusMethod { AUTO, THICKNESS, TARGET, MANUAL, LEVER, DIAMETER, TOUCH }

// SetOriginFragment fixes rotary CNC to Advanced and rotary laser to Basic.
// Laser height is checked separately from XY(B), as in A400LaserSetZModeSelectFragment.
internal fun originGroups(type: WorkType, rotary: Boolean, advanced: Boolean): List<String> {
    val cnc = type == WorkType.CNC
    val axes = (if (cnc) "XYZ" else "XY") + if (rotary) "B" else ""
    return if (if (rotary) cnc else advanced) axes.map { it.toString() } else listOf(axes)
}

internal fun focusMethods(head: Int, rotary: Boolean): List<FocusMethod> = when {
    head == 2 -> listOf(FocusMethod.MANUAL)
    head !in setOf(14, 19, 20, 23) -> emptyList()
    rotary -> listOf(FocusMethod.DIAMETER, FocusMethod.TOUCH) + listOfNotNull(FocusMethod.MANUAL.takeIf { head == 14 })
    head == 14 -> listOf(FocusMethod.AUTO, FocusMethod.THICKNESS, FocusMethod.TARGET, FocusMethod.MANUAL)
    else -> listOf(FocusMethod.THICKNESS, FocusMethod.LEVER)
}

/** The drawing is in work coordinates. Unwrap B into surface distance to preserve aspect ratio. */
internal data class BoundaryPreview(val horizontal: ClosedFloatingPointRange<Double>, val y: ClosedFloatingPointRange<Double>)

internal fun JobMetadata.boundaryPreview(): BoundaryPreview? {
    val horizontal = when (isRotate) {
        true -> {
            val scale = (diameterMm?.takeIf { it > 0 } ?: return null) * PI / 360
            val b = previewBounds('B') ?: return null
            b.start * scale..b.endInclusive * scale
        }
        false, null -> previewBounds('X') ?: return null
    }
    val y = previewBounds('Y') ?: return null
    if (listOf(horizontal, y).any { it.isEmpty() || !(it.endInclusive - it.start).isFinite() }) return null
    return BoundaryPreview(horizontal, y)
}
