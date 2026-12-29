package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ProtocolException
import org.junit.Assert.*
import org.junit.Test

class CalibrationCommandsTest {
    @Test fun liveZOffsetSignedLayoutAndBareLevelStateFollowA400NotGenericResponseAssumptions() {
        val set = CalibrationCommands.liveZOffset(7, Extruder.RIGHT, FixedPoint(-125))
        assertArrayEquals(byteArrayOf(7, 1, 0x83.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte()), set.payload)
        assertEquals(0x19, set.completion!!.commandId)
        val values = CalibrationCommands.liveZOffsets(7).decodeResponse(byteArrayOf(0, 7, 1, 1, 0x83.toByte(), -1, -1, -1)).value!!
        assertEquals(-0.125, values.single().millimeters, 0.0)
        assertThrows(ProtocolException::class.java) { CalibrationCommands.liveZOffsets(8).decodeResponse(byteArrayOf(0, 7, 0)) }
    }

    @Test fun controllerLimitsAndSeparateCompletionsAreRetained() {
        assertThrows(IllegalArgumentException::class.java) { CalibrationCommands.liveZOffset(0, Extruder.LEFT, FixedPoint(501)) }
        assertThrows(IllegalArgumentException::class.java) { CalibrationCommands.startBed(12) }
        val exit = CalibrationCommands.exit(true)
        assertArrayEquals(byteArrayOf(1), exit.payload)
        assertEquals(0, exit.decodeImmediateResult(byteArrayOf(0)))
        assertEquals(8, exit.completion!!.decode(byteArrayOf(8)).result)
        assertEquals(BedProbeProgress(0, 9, 0), CalibrationCommands.decodeBedProbeProgress(byteArrayOf(0, 9, 0)))
        assertThrows(ProtocolException::class.java) { CalibrationCommands.decodeBedProbeProgress(byteArrayOf(0, 9)) }
    }

    @Test fun manualPointBoundsFollowSelectedGridAndCompletionIsSeparateFromAcceptance() {
        for ((grid, point) in listOf(1 to 1, 12 to 1, 3 to 0, 3 to 10, 11 to 122)) {
            assertThrows(IllegalArgumentException::class.java) { CalibrationCommands.probePoint(grid, point) }
        }
        val point = CalibrationCommands.probePoint(11, 121)
        assertArrayEquals(byteArrayOf(121), point.payload)
        assertEquals(0, point.decodeImmediateResult(byteArrayOf(0)))
        assertEquals(0x0b, point.completion!!.commandId)
        assertEquals(8, point.completion.decode(byteArrayOf(8)).result)
    }
}
