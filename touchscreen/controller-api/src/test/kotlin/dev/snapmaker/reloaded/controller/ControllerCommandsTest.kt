package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ProtocolException
import dev.snapmaker.reloaded.protocol.SacpFrame
import org.junit.Assert.*
import org.junit.Test

class ControllerCommandsTest {
    @Test fun replacementEntryAndRestartAnnouncementDoNotImplyPowerRestoration() {
        val enter = SystemCommands.enterReplacement(true)
        assertEquals(1 to 0x3d, enter.commandSet to enter.commandId)
        assertArrayEquals(byteArrayOf(1), enter.payload)
        assertArrayEquals(byteArrayOf(0), SystemCommands.enterReplacement(false).payload)
        assertNull(enter.completion)
        val restart = SystemCommands.restart()
        assertEquals(1 to 3, restart.commandSet to restart.commandId)
        assertArrayEquals(byteArrayOf(), restart.payload)
        val announcement = checkNotNull(restart.completion)
        assertEquals(0, announcement.decode(byteArrayOf()).result)
        assertThrows(ProtocolException::class.java) { announcement.decode(byteArrayOf(0)) }
        val frame = SacpFrame(2, 1, 0, 0x1234, 1, 4, byteArrayOf())
        val ack = announcement.acknowledge(frame)
        assertEquals(listOf(1, 2, 1, 0x1234, 1, 4),
            listOf(ack.receiverId, ack.senderId, ack.attribute, ack.sequence, ack.commandSet, ack.commandId))
        assertArrayEquals(byteArrayOf(0), ack.payload)
    }

    @Test fun bedAndHotendUseWholeSignedTemperaturesNotFloatProps() {
        assertArrayEquals(byteArrayOf(7, -1, 0x2c, 1), BedCommands.temperatureWithMode(7, 300, null).payload)
        assertArrayEquals(byteArrayOf(7, 0), BedCommands.heatMode(7, BedHeatMode.CENTER).payload)
        assertArrayEquals(byteArrayOf(9, 1, 0xff.toByte(), 0x7f), FdmCommands.temperature(9, Extruder.RIGHT, 32767).payload)
        assertArrayEquals(byteArrayOf(9, 0, -1, -1), FdmCommands.temperature(9, Extruder.LEFT, -1).payload)
        assertThrows(IllegalArgumentException::class.java) { FdmCommands.temperature(9, Extruder.LEFT, 32768) }
        assertThrows(IllegalArgumentException::class.java) { BedCommands.temperatureWithMode(7, 32768, BedHeatMode.GLOBAL) }
    }

    @Test fun fdmUsesModuleKeyAndActiveExtruderMotionOrder() {
        assertArrayEquals(byteArrayOf(9, 1), FdmCommands.selectExtruder(9, Extruder.RIGHT).payload)
        assertArrayEquals(byteArrayOf(9, 2, -1), FdmCommands.fan(9, FdmFan.NOZZLE, 255).payload)
        // ToolHeadFDM::filament_detect_ctrl uses zero to ENABLE runout detection.
        assertArrayEquals(byteArrayOf(9, 1, 0), FdmCommands.filamentDetection(9, Extruder.RIGHT, true).payload)
        val motion = FdmCommands.extrude(9, ExtrusionOrder.RETRACT_THEN_EXTRUDE, ExtrusionStep(2, 60), ExtrusionStep(1, 120))
        assertArrayEquals(byteArrayOf(9, 1, 0xd0.toByte(), 7, 0, 0, 0x60, 0xea.toByte(), 0, 0,
            0xe8.toByte(), 3, 0, 0, 0xc0.toByte(), 0xd4.toByte(), 1, 0), motion.payload)
        assertThrows(ArithmeticException::class.java) {
            FdmCommands.extrude(9, ExtrusionOrder.EXTRUDE_THEN_RETRACT, ExtrusionStep(Int.MAX_VALUE, 60), ExtrusionStep(0, 0))
        }
        assertThrows(IllegalArgumentException::class.java) { FdmCommands.fan(9, FdmFan.LEFT_MODULE, 256) }
    }

    @Test fun nozzleOffsetWritesOneAbsoluteRightAxisWithSignedMilliunits() {
        val command = FdmCommands.rightNozzleOffset(7, MotionAxis.Y, FixedPoint(-80))
        assertEquals(0x10, command.commandSet)
        assertEquals(7, command.commandId)
        assertArrayEquals(byteArrayOf(7, 1, 1, 1, 0xb0.toByte(), -1, -1, -1), command.payload)
        assertNull(command.completion)
        assertThrows(IllegalArgumentException::class.java) {
            FdmCommands.rightNozzleOffset(7, MotionAxis.X, FixedPoint(0))
        }
    }

    @Test fun motionUsesPackedAxisInt32ArrayThenUint16FeedrateAndLogicalType() {
        val positions = listOf(AxisPosition(MotionAxis.X, FixedPoint(1250)), AxisPosition(MotionAxis.Z, FixedPoint(-2000)))
        val expected = byteArrayOf(2, 0, 0xe2.toByte(), 4, 0, 0, 2, 0x30, 0xf8.toByte(), -1, -1)
        assertArrayEquals(expected, MotionCommands.origin(positions).payload)
        assertArrayEquals(expected + byteArrayOf(0x08, 7, 0), MotionCommands.move(positions, 1800).payload)
        assertThrows(IllegalArgumentException::class.java) { MotionCommands.move(listOf(AxisPosition(MotionAxis.C, FixedPoint(0))), 1800) }
        assertThrows(IllegalArgumentException::class.java) { MotionCommands.move(positions, 65536) }
        assertThrows(IllegalArgumentException::class.java) { MotionCommands.origin(positions + positions.first()) }
        assertEquals(1250, FixedPoint.fromUnits(1.25).milliunits)
        assertEquals(0, FixedPoint.fromUnits(-0.0005).milliunits)
        assertEquals(Int.MIN_VALUE, FixedPoint.fromUnits(Int.MIN_VALUE / 1000.0).milliunits)
        listOf(Double.NaN, Double.POSITIVE_INFINITY, 2147483.648, -2147483.649).forEach {
            assertThrows(IllegalArgumentException::class.java) { FixedPoint.fromUnits(it) }
        }
    }

    @Test fun completionDecodersSeparateImmediateAcceptanceFromResultsAndCoordinates() {
        val home = MotionCommands.home(HomeAxis.Z)
        assertEquals(0, home.decodeImmediateResult(byteArrayOf(0)))
        assertEquals(2, home.completion!!.decode(byteArrayOf(2)).result)
        val coordinates = byteArrayOf(0, 0, 1, 1, 1, 0, 0xe2.toByte(), 4, 0, 0, 1, 0, 0, 0, 0, 0)
        val move = MotionCommands.move(listOf(AxisPosition(MotionAxis.X, FixedPoint(1250))), 0)
        val value = move.completion!!.decode(coordinates).value!!
        assertTrue(value.homed); assertTrue(value.offsetAligned)
        assertEquals(1.25, value.coordinates.single().value, 0.0)
        assertNull(move.completion.decode(byteArrayOf(247.toByte())).value)
        assertThrows(ProtocolException::class.java) { move.completion.decode(coordinates.copyOf(coordinates.size - 1)) }
        assertThrows(ProtocolException::class.java) { home.decodeImmediateResult(byteArrayOf(0, 0)) }
        val request = SacpFrame(2, 1, 0, 0x1234, 1, 0x33, coordinates)
        val ack = move.completion.acknowledge(request)
        assertEquals(1, ack.receiverId); assertEquals(2, ack.senderId); assertEquals(0x1234, ack.sequence)
        assertEquals(1, ack.attribute); assertArrayEquals(byteArrayOf(0), ack.payload)
        assertThrows(IllegalArgumentException::class.java) { home.completion.acknowledge(request) }
    }
}
