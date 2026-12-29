package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.protocol.ProtocolException
import org.junit.Assert.*
import org.junit.Test

class JobTuningWireTest {
    @Test fun signedPercentagesAndDualArraysPreserveControllerLayout() {
        assertArrayEquals(byteArrayOf(7, 1, 0xfa.toByte(), 0), JobTuningWire.set(7, 1, 250))
        assertEquals(PercentSetting(7, 1, -5), JobTuningWire.decodeSet(byteArrayOf(7, 1, -5, -1)))
        assertEquals(listOf(100, -5), JobTuningWire.decodeReply(byteArrayOf(0, 7, 2, 100, 0, -5, -1), 7).values)
        assertThrows(ProtocolException::class.java) { JobTuningWire.decodeReply(byteArrayOf(0, 8, 0), 7) }
        assertThrows(ProtocolException::class.java) { JobTuningWire.decodeReply(byteArrayOf(0, 7, 2, 100, 0), 7) }
        assertNull(JobTuningWire.decodeReply(byteArrayOf(12, 7), 7).values)
    }
}
