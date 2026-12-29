package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.protocol.CncStatus
import dev.snapmaker.reloaded.protocol.EnclosureDoorCheck
import dev.snapmaker.reloaded.protocol.EnclosureStatus
import org.junit.Assert.*
import org.junit.Test

class CncSpindleTest {
    private val rpm = CncSpindle.forDevice(15)
    private val stopped = CncStatus(7, 2, false, 0, 1, 0, 0, 0, 8500)
    private val closed = EnclosureStatus(9, 2, 0, listOf(EnclosureDoorCheck(2, true)), false, 0)

    @Test fun startRequiresExactStoppedReadbackAndCncDoorDetection() {
        assertTrue(rpm.canStart(7, 8500, stopped, closed))
        for (invalid in listOf(stopped.copy(key = 8), stopped.copy(status = 5), stopped.copy(runState = 1),
            stopped.copy(runState = 2), stopped.copy(currentPower = 1), stopped.copy(currentRpm = 1),
            stopped.copy(targetRpm = 8000), stopped.copy(controlMode = 0))) {
            assertFalse(rpm.canStart(7, 8500, invalid, closed))
        }
        for (invalid in listOf(null, closed.copy(status = 5), closed.copy(doorOpen = true),
            closed.copy(doorChecks = listOf(EnclosureDoorCheck(1, true))),
            closed.copy(doorChecks = listOf(EnclosureDoorCheck(2, false))),
            closed.copy(doorChecks = closed.doorChecks + closed.doorChecks))) {
            assertFalse(rpm.canStart(7, 8500, stopped, invalid))
        }
    }

    @Test fun onlyHeadSpecificStepsCanBeSentAndZeroNeverStarts() {
        val standard = CncSpindle.forDevice(1)
        assertArrayEquals(byteArrayOf(7, 100), standard.setTarget(7, 100).payload)
        assertArrayEquals(byteArrayOf(7, 0x50, 0x46, 0, 0), rpm.setTarget(7, 18000).payload)
        for (invalid in listOf(0, 7500, 8499, 18500)) {
            assertThrows(IllegalStateException::class.java) { rpm.setTarget(7, invalid) }
        }
        assertThrows(IllegalStateException::class.java) { standard.setTarget(7, 8000) }
        val power = stopped.copy(controlMode = 0)
        assertFalse(standard.canStart(7, 0, power, closed))
        assertTrue(standard.canStart(7, 5, power.copy(targetPower = 5), closed))
    }
}
