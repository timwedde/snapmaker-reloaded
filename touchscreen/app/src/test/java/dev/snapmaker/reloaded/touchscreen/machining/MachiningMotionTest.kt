package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import org.junit.Assert.assertThrows
import org.junit.Test

class MachiningMotionTest {
    private val dimensions = MachineDimensions((0..2).map { AxisValue(it, 400.0) }, emptyMap())
    private fun report(x: Double = -10.0, shift: Double = -110.0, b: Double = 0.0) =
        CoordinateInfo(true, 1, true,
            listOf(x, 10.0, 20.0, 0.0, b).mapIndexed(::AxisValue),
            listOf(shift, 0.0, 0.0, 0.0, 0.0).mapIndexed(::AxisValue))
    private fun target(axis: MotionAxis, value: Double) = listOf(AxisPosition(axis, FixedPoint.fromUnits(value)))

    @Test fun travelUsesMachineFrameAndBRequiresRotary() {
        validateMotion(report(), target(MotionAxis.X, -109.0), false, dimensions)
        assertThrows(IllegalArgumentException::class.java) {
            validateMotion(report(), target(MotionAxis.X, 291.0), false, dimensions)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateMotion(report(), target(MotionAxis.B, 90.0), false, dimensions)
        }
        validateMotion(report(), target(MotionAxis.B, -90.0), true, dimensions)
        assertThrows(IllegalStateException::class.java) {
            validateMotion(report().copy(homed = false), target(MotionAxis.B, -90.0), true, dimensions)
        }
    }

    @Test fun originMustPreservePhysicalPositionAndMoveMustPreserveShift() {
        val zero = target(MotionAxis.X, 0.0)
        verifyMotion(report(), report(x = 0.0, shift = -100.0), zero, true)
        verifyMotion(report(), report(x = -0.001), zero, false)
        assertThrows(IllegalStateException::class.java) { verifyMotion(report(), report(x = 0.0), zero, true) }
        assertThrows(IllegalStateException::class.java) { verifyMotion(report(), report(x = 0.0, shift = -100.0), zero, false) }
        assertThrows(IllegalStateException::class.java) { verifyMotion(report(), report(x = 0.0, b = 90.0), zero, false) }
        assertThrows(IllegalStateException::class.java) { verifyMotion(report(), report(), zero, false) }
    }
}
