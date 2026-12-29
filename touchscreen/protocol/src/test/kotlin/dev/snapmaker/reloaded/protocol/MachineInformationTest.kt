package dev.snapmaker.reloaded.protocol

import org.junit.Assert.*
import org.junit.Test

class MachineInformationTest {
    @Test fun linearQueryDecodesPackedGpioStateAndRejectsWrongModule() {
        val response = payload { u8(0); u8(9); u8(1); u8(1); u8(0); i32(40000) }
        val result = MachineInformationCommands.linearStatus(9).decodeResponse(response)
        assertTrue(result.homed)
        assertTrue(result.endstop)
        assertFalse(result.endstopEnabled)
        assertEquals(40.0, result.lead, 0.0)
        assertThrows(ProtocolException::class.java) { MachineInformationCommands.linearStatus(8).decodeResponse(response) }
        assertThrows(ProtocolException::class.java) { MachineInformationCommands.linearStatus(9).decodeResponse(response + 0) }
        assertThrows(ProtocolException::class.java) { MachineInformationCommands.linearStatus(9).decodeResponse(response.copyOf(response.size - 1)) }
    }

    @Test fun laserQueryPreservesRawFocalLengthAndParsesNativeFanOrder() {
        val response = payload {
            u8(0); u8(6); u8(2); i32(750); i32(50000); i32(150000); i32(12345); i32(25000)
            u8(1); u8(0); u8(2); u8(255)
        }
        val result = MachineInformationCommands.laserStatus(6).decodeResponse(response)
        assertEquals(750, result.focalLengthWord)
        assertEquals(50.0, result.platformHeight, 0.0)
        assertEquals(12.345, result.currentPower, 0.0)
        assertEquals(FanInfo(0, 2, 255), result.fans.single())
        assertThrows(ProtocolException::class.java) { MachineInformationCommands.laserStatus(7).decodeResponse(response) }
        assertThrows(ProtocolException::class.java) { MachineInformationCommands.laserStatus(6).decodeResponse(response.copyOf(response.size - 1)) }
    }

    @Test fun laserSafetySupportsConcatenatedSignedNativeReportsAndRejectsDuplicates() {
        fun record(key: Int) = payload { u8(0); u8(key); u8(3); i32(-5000); i32(1250); i32(-2250) }
        val reports = LaserSafetyReports.decode(record(6) + record(7))
        assertEquals(2, reports.size)
        assertEquals(-5.0, reports.first().temperature, 0.0)
        assertEquals(-2.25, reports.first().roll, 0.0)
        assertThrows(ProtocolException::class.java) { LaserSafetyReports.decode(record(6) + record(6)) }
        assertThrows(ProtocolException::class.java) { LaserSafetyReports.decode(record(6).copyOf(5)) }
        assertEquals(65535, MachineInformationCommands.fireSensitivity(6).decodeResponse(byteArrayOf(0, -1, -1)))
        assertThrows(ProtocolException::class.java) { MachineInformationCommands.fireSensitivity(6).decodeResponse(byteArrayOf(1)) }
    }
}
