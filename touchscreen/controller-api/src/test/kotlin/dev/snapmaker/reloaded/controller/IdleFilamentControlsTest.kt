package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ExtruderInfo
import dev.snapmaker.reloaded.protocol.FdmStatus
import org.junit.Assert.*
import org.junit.Test

class IdleFilamentControlsTest {
    private val left = ExtruderInfo(0, 0, 0, 1, 0, 0.4, 200.0, 200.0)
    private val right = left.copy(index = 1, activeStatus = 0)
    private val status = FdmStatus(7, 2, 0, listOf(left, right), emptyList())

    @Test fun readinessRequiresOneSelectedActiveNozzleAndNormalModule() {
        assertTrue(IdleFilamentControls.canExtrude(status, Extruder.LEFT))
        assertFalse(IdleFilamentControls.canExtrude(status, Extruder.RIGHT))
        assertTrue(IdleFilamentControls.canExtrude(status.copy(extruders = listOf(
            left.copy(activeStatus = 0), right.copy(activeStatus = 1),
        )), Extruder.RIGHT))
        listOf(0, 1, 3).forEach {
            assertFalse(IdleFilamentControls.canExtrude(status.copy(status = it), Extruder.LEFT))
        }
        listOf(emptyList(), listOf(right), listOf(left, right.copy(activeStatus = 1)), listOf(left, left)).forEach {
            assertFalse(IdleFilamentControls.canExtrude(status.copy(extruders = it), Extruder.LEFT))
        }
        listOf(left.copy(nozzleType = 0xff), left.copy(nozzleDiameter = 0.0)).forEach { missing ->
            assertFalse(IdleFilamentControls.canExtrude(status.copy(extruders = listOf(missing)), Extruder.LEFT))
        }
        // Idle manual load/unload must work whether the sensor reports presence or runout.
        assertTrue(IdleFilamentControls.canExtrude(status.copy(extruders = listOf(left.copy(filamentStatus = 1))), Extruder.LEFT))
    }

    @Test fun readinessHonorsInclusiveTemperatureWindowAndControllerColdFloor() {
        fun ready(current: Double, target: Double) = IdleFilamentControls.canExtrude(
            status.copy(extruders = listOf(left.copy(currentTemperature = current, targetTemperature = target))),
            Extruder.LEFT,
        )
        assertTrue(ready(197.0, 200.0))
        assertTrue(ready(203.0, 200.0))
        assertFalse(ready(196.99, 200.0))
        assertFalse(ready(203.01, 200.0))
        assertTrue(ready(170.0, 170.0))
        assertFalse(ready(169.99, 170.0))
        assertFalse(ready(160.0, 160.0))
        assertFalse(ready(200.0, 0.0))
        assertFalse(ready(200.0, -200.0))
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach {
            assertFalse(ready(it, 200.0))
            assertFalse(ready(200.0, it))
            assertFalse(ready(it, it))
        }
    }
}
