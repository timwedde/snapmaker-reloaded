package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.protocol.LaserStatus
import org.junit.Assert.*
import org.junit.Test

class LaserMeasurementTest {
    private fun axes(z: Double) = (0..4).map { AxisValue(it, if (it == 2) z else 0.0) }
    private val work = CoordinateInfo(true, 1, false, axes(-2.123), axes(-62.124))
    private val status = LaserStatus(7, 2, 10000, 50.001, 150.001, 0.0, 0.0, emptyList())

    @Test fun platformGaugeAndRotaryRadiusUseMachineZAndStockRounding() {
        for (head in listOf(14, 19, 20, 23)) {
            assertEquals(50001, laserHeight(head, work, false, "")?.milliunits)
        }
        assertNull(laserHeight(2, work, false, ""))
        assertEquals(55001, laserHeight(2, work, true, "10.001")?.milliunits)
        assertEquals(55001, laserHeight(20, work.copy(coordinateSystem = 0, coordinates = axes(60.001),
            originOffsets = axes(0.0)), true, "10")?.milliunits)
    }

    @Test fun rejectUnhomedMalformedOrImpossibleCaptures() {
        for (invalid in listOf(work.copy(homed = false), work.copy(coordinateSystem = 0),
            work.copy(originOffsets = axes(0.0).drop(3)), work.copy(coordinates = axes(Double.NaN)))) {
            assertNull(laserHeight(14, invalid, false, ""))
        }
        for (invalid in listOf("0.999", "300.001", "1.0001", "121", "", "NaN")) {
            assertNull(laserHeight(14, work, true, invalid))
        }
    }

    @Test fun estimatesUseDifferentBasesAndRejectMissingFocusOrImpossibleTravel() {
        assertEquals(63001, status.focusEstimate(14, false, "3")?.milliunits)
        assertEquals(161502, status.focusEstimate(14, true, "3.001")?.milliunits)
        assertNull(status.copy(focalLengthWord = 0).focusEstimate(14, false, "3"))
        assertNull(status.focusEstimate(14, false, "400"))
        assertEquals(53001, status.focusEstimate(20, false, "3")?.milliunits)
        assertEquals(151502, status.focusEstimate(23, true, "3.001")?.milliunits)
        assertNull(status.focusEstimate(2, false, "3"))
        assertFalse(status.copy(targetPower = 1.0).outputZero())
        assertFalse(status.copy(status = 5).outputZero())
    }
}
