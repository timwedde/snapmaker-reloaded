package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.protocol.MachineDimensions
import org.junit.Assert.*
import org.junit.Test

class ManualFocusSweepTest {
    private fun axes(x: Double, y: Double, z: Double) =
        listOf(x, y, z, 0.0, 0.0).mapIndexed { index, value -> AxisValue(index, value) }

    @Test fun wholePatternMustFitInMachineCoordinatesIncludingLowerFirmwareLimit() {
        val travel = MachineDimensions(axes(400.0, 400.0, 400.0), emptyMap())
        val center = CoordinateInfo(true, 1, false, axes(0.0, 0.0, 0.0), axes(-20.0, -390.0, -16.0))
        assertTrue(sweepFits(center, travel))
        for (invalid in listOf(axes(-0.1, 0.0, 0.0), axes(0.0, 0.1, 0.0),
            axes(0.0, 0.0, -1.0), axes(361.0, 0.0, 0.0), axes(0.0, 0.0, 380.0))) {
            assertFalse(sweepFits(center.copy(coordinates = invalid), travel))
        }
        assertFalse(sweepFits(center.copy(homed = false), travel))
    }

    @Test fun lineOffsetsExcludeContactClearanceAndNeverWrapFocalStorage() {
        assertEquals(6000, sweepLift(4000).milliunits)
        assertEquals(31000, sweepLift(30000).milliunits)
        assertEquals(25000, lineFocus(30000, 1)?.milliunits)
        assertEquals(30000, lineFocus(30000, 11)?.milliunits)
        assertEquals(35000, lineFocus(30000, 21)?.milliunits)
        assertNull(lineFocus(5000, 1))
        assertNull(lineFocus(65000, 12))
        assertNull(lineFocus(30000, 0))
    }
}
