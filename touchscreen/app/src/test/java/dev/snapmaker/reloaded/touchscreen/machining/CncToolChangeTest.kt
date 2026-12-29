package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import org.junit.Assert.*
import org.junit.Test

class CncToolChangeTest {
    private fun axes(x: Double = 0.0, z: Double) = (0..4).map {
        AxisValue(it, when (it) { 0 -> x; 2 -> z; else -> 0.0 })
    }
    private val first = CoordinateInfo(true, 1, true, axes(z = -1.125), axes(z = -90.0))
    private val change = CncToolChange(first)

    @Test fun retractUsesMachineLimitAndNewContactRestoresOldLogicalZ() {
        assertEquals(310000, change.retract(400.0).position.milliunits)
        assertThrows(IllegalArgumentException::class.java) { change.retract(80.0) }
        assertEquals(-1125, change.restore(first.copy(coordinates = axes(z = 3.125))).position.milliunits)
    }

    @Test fun changingReferenceFrameOrOtherAxesInvalidatesFirstTouch() {
        for (invalid in listOf(first.copy(homed = false), first.copy(coordinateSystem = 0),
            first.copy(originOffsets = axes(z = -91.0)), first.copy(coordinates = axes(x = 0.1, z = 2.0)))) {
            assertThrows(IllegalStateException::class.java) { change.restore(invalid) }
        }
    }
}
