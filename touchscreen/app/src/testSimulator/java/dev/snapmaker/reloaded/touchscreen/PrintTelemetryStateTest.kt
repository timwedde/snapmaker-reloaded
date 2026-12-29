package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.jobs.*
import org.junit.Assert.*
import org.junit.Test

class PrintTelemetryStateTest {
    @Test fun invalidReportsKeepTheLastSnapshotAndRecoverIndependentlyWithoutChangingQueryConfirmation() {
        val nozzles = (0..1).map { ExtruderInfo(it, 0, 0, if (it == 0) 1 else 0, 0, 0.4, 20.0, 200.0) }
        val fans = (0..2).map { FanInfo(it, it, 0) }
        val bed = BedStatus(8, (0..1).map { BedZone(it, 20.0, 60) }, 0)
        val queried = PrintTuningState(7, 2, listOf(100, 100), listOf(100, 100),
            FdmStatus(7, 2, 1, nozzles, fans), bed, emptyList(), true)
        val display = PrintTelemetryState()
        display.snapshot = queried
        display.bed(emptyList()); display.fans(emptyList())
        assertSame(queried, display.snapshot)
        assertEquals(setOf(PrintTelemetry.BED, PrintTelemetry.FANS), display.unavailable.value)
        val warmBed = bed.copy(zones = bed.zones.map { it.copy(currentTemperature = 55.0) })
        display.bed(listOf(warmBed))
        assertEquals(warmBed, display.snapshot!!.bed)
        assertEquals(setOf(PrintTelemetry.FANS), display.unavailable.value)
        display.fans(listOf(FdmFanReport(7, fans.map { it.copy(speed = 128) })))
        assertTrue(display.unavailable.value.isEmpty())
        assertEquals(128, display.snapshot!!.fdm.fans.first().speed)
        assertEquals(0, queried.fdm.fans.first().speed)
        assertEquals(20.0, queried.bed.zones.first().currentTemperature, 0.0)
        display.snapshot = null
        display.bed(listOf(warmBed))
        assertNull(display.snapshot)
    }
}
