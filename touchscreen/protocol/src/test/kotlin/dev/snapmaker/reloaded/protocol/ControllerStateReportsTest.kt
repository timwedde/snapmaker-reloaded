package dev.snapmaker.reloaded.protocol

import org.junit.Assert.*
import org.junit.Test

class ControllerStateReportsTest {
    @Test fun preservesUnknownStatesAndRejectsMissingOrInvalidMotionFields() {
        val reported = ControllerStateReports.decode(byteArrayOf(0, 255.toByte(), 1))
        assertEquals(255, reported.rawState)
        assertNull(reported.mode)
        assertTrue(reported.motionQueued)
        assertEquals(ControllerMode.PRINTING, ControllerStateReports.decode(byteArrayOf(0, 2, 0)).mode)
        for (invalid in listOf(byteArrayOf(0, 2), byteArrayOf(0, 2, 2), byteArrayOf(0, 2, 0, 0), byteArrayOf(6))) {
            assertThrows(ProtocolException::class.java) { ControllerStateReports.decode(invalid) }
        }
    }
}
