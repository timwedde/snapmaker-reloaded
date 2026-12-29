package dev.snapmaker.reloaded.protocol

import org.junit.Assert.*
import org.junit.Test

/** Fixtures follow packed structs/manual serialization in the A400 source, not device captures. */
class ModuleStatusTest {
    @Test fun emergencyInputRequiresAnExactSuccessfulBoolean() {
        val query = ReadOnlyCommands.emergencyStopPressed()
        assertFalse(query.decodeResponse(byteArrayOf(0, 0)))
        assertTrue(query.decodeResponse(byteArrayOf(0, 1)))
        for (body in listOf(byteArrayOf(), byteArrayOf(0), byteArrayOf(1, 0), byteArrayOf(0, 2), byteArrayOf(0, 0, 0)))
            assertThrows(ProtocolException::class.java) { query.decodeResponse(body) }
    }

    // toolhead_cnc.h CNCToolHeadInfo and toolhead_cnc.cpp send_cnc_head_info_to_hmi.
    // Current RPM exceeds signed int32; run state 2 differs from control mode 1.
    private val cnc = hex("00 09 02 00 02 01 21 64 ffffffff 30750000")
    // enclosure.cpp send_enclosure_info_to_hmi (also registered by EnclosureA400).
    private val enclosure = hex("00 10 02 50 03 0000 0101 0200 01 ff")
    // purifier.h PurifierHeadInfo/PurifierStatus and purifier.cpp send_purifier_info_to_hmi.
    private val purifier = hex("00 07 02 01 00 03 02 01")

    @Test fun `machine size preserves unscaled home words and rejects invalid geometry`() {
        val query = ReadOnlyCommands.machineDimensions()
        val bytes = hex("00 03 00 d8350600 01 d8350600 02 a0680600 03 00 feffffff 01 00000000 02 07000000")
        val size = query.decodeResponse(bytes)
        assertEquals(listOf(AxisValue(0, 407.0), AxisValue(1, 407.0), AxisValue(2, 420.0)), size.lengths)
        assertEquals(mapOf(0 to -2, 1 to 0, 2 to 7), size.homeOffsetWords)
        for (invalid in listOf(bytes.dropLast(1).toByteArray(), bytes + byteArrayOf(0),
            bytes.copyOf().also { it[7] = 0 }, bytes.copyOf().also { it[23] = 0 },
            bytes.copyOf().also { for (i in 3..6) it[i] = 0 }))
            assertThrows(ProtocolException::class.java) { query.decodeResponse(invalid) }
    }

    @Test fun `nozzle offset query decodes right XYZ and rejects ambiguous or malformed records`() {
        val query = ReadOnlyCommands.rightNozzleOffsets(7)
        assertArrayEquals(byteArrayOf(7), query.payload)
        val reply = hex("00 03 01 00 90650000 01 01 00000000 01 02 24faffff")
        assertEquals(listOf(AxisValue(0, 26.0), AxisValue(1, 0.0), AxisValue(2, -1.5)), query.decodeResponse(reply))
        for (invalid in listOf(reply.dropLast(1).toByteArray(), reply + byteArrayOf(0),
            reply.copyOf().also { it[2] = 0 }, reply.copyOf().also { it[9] = 0 },
            reply.copyOf().also { it[15] = 3 }, reply.copyOf().also { it[0] = 6 })) {
            assertThrows(ProtocolException::class.java) { query.decodeResponse(invalid) }
        }
    }

    @Test fun `FDM subscription records concatenate by module without dropping later records`() {
        val first = hex("00 07 01 0000000000 90010000 d8590000 00000000")
        val second = hex("00 08 01 0101010100 90010000 00000000 400d0300")
        val reports = FdmReports.decode(first + second)
        assertEquals(listOf(7, 8), reports.map { it.key })
        assertEquals(1, reports[1].extruders.single().filamentDetectionStatus)
        assertEquals(200.0, reports[1].extruders.single().targetTemperature, 0.0)
        assertThrows(ProtocolException::class.java) { FdmReports.decode(first + second.dropLast(1)) }
        assertThrows(ProtocolException::class.java) { FdmReports.decode(first + first) }
    }

    @Test fun `packed bed reports retain signed current uint16 target mode and module boundaries`() {
        val first = payload {
            u8(0); u8(8); u8(2)
            u8(0); i32(-1250); u16(110)
            u8(1); i32(32500); u16(80)
            u8(1)
        }
        val second = first.copyOf().also { it[1] = 9 }
        val reports = BedReports.decode(first + second)
        assertEquals(listOf(8, 9), reports.map { it.key })
        assertEquals(BedStatus(8, listOf(BedZone(0, -1.25, 110), BedZone(1, 32.5, 80)), 1), reports[0])
        assertEquals(reports[0], ReadOnlyCommands.bedStatus(8).decodeResponse(first))
        for (length in second.indices) {
            assertThrows(ProtocolException::class.java) { BedReports.decode(second.copyOf(length)) }
        }
        assertThrows(ProtocolException::class.java) { BedReports.decode(first + second.dropLast(1)) }
        assertThrows(ProtocolException::class.java) { BedReports.decode(first + first) }
        assertThrows(ProtocolException::class.java) { BedReports.decode(byteArrayOf(7)) }
    }

    @Test fun `packed fan reports retain full byte speeds and concatenate module records`() {
        val first = hex("00 07 03 000000 01017f 0202ff")
        val second = hex("00 08 02 000001 0102fe")
        val reports = FanReports.decode(first + second)
        assertEquals(listOf(7, 8), reports.map { it.key })
        assertEquals(listOf(FanInfo(0, 0, 0), FanInfo(1, 1, 127), FanInfo(2, 2, 255)), reports[0].fans)
        assertEquals(listOf(FanInfo(0, 0, 1), FanInfo(1, 2, 254)), reports[1].fans)
        for (length in second.indices) {
            assertThrows(ProtocolException::class.java) { FanReports.decode(second.copyOf(length)) }
        }
        assertThrows(ProtocolException::class.java) { FanReports.decode(first + second.dropLast(1)) }
        assertThrows(ProtocolException::class.java) { FanReports.decode(first + first) }
        assertThrows(ProtocolException::class.java) { FanReports.decode(byteArrayOf(7)) }
    }

    @Test fun `dryer query header is distinct from keyless concatenated reports`() {
        // drybox.cpp: query includes key/status; A0 callbacks contribute only result + readings.
        val body = hex("01 fbff 4b00 5000 ffff 3200 ffffffff 80510100 01000080 00 01")
        val report = byteArrayOf(0) + body
        val query = byteArrayOf(0, 11, 2) + body
        val readings = DryerReadings(1, -5, 75, 80, 65535, 50, 4294967295L, 86400L, 2147483649L, 0, 1)
        assertEquals(DryerStatus(11, 2, readings), ReadOnlyCommands.dryerStatus(11).decodeResponse(query))
        assertEquals(listOf(readings, readings), DryerReports.decode(report + report))
        assertThrows(ProtocolException::class.java) { ReadOnlyCommands.dryerStatus(12).decodeResponse(query) }
        assertThrows(ProtocolException::class.java) { ReadOnlyCommands.dryerStatus(11).decodeResponse(report) }
        assertThrows(ProtocolException::class.java) { DryerReports.decode(query) }
        for (size in report.indices) {
            assertThrows(ProtocolException::class.java) { DryerReports.decode(report.copyOf(size)) }
        }
        assertThrows(ProtocolException::class.java) { DryerReports.decode(report + report.dropLast(1)) }
        assertThrows(ProtocolException::class.java) { DryerReports.decode(report.copyOf().also { it[0] = 6 }) }
    }

    @Test fun `CNC packed status retains unsigned RPM and wire field order`() {
        val status = ReadOnlyCommands.cncStatus(9).decodeResponse(cnc)
        assertEquals(CncStatus(9, 2, false, 2, 1, 33, 100, 4294967295L, 30000L), status)
    }

    @Test fun `Artisan enclosure includes per-work-type checks and open door`() {
        val status = ReadOnlyCommands.enclosureStatus(16).decodeResponse(enclosure)
        assertEquals(EnclosureStatus(16, 2, 80, listOf(
            EnclosureDoorCheck(0, false), EnclosureDoorCheck(1, true), EnclosureDoorCheck(2, false)
        ), true, 255), status)
    }

    @Test fun `purifier lifetime is an enum level and filter presence is independent of fan`() {
        assertEquals(PurifierStatus(7, 2, true, false, 3, 2, true),
            ReadOnlyCommands.purifierStatus(7).decodeResponse(purifier))
    }

    @Test fun `laser lock response has no echoed key`() {
        val request = ReadOnlyCommands.laserSafetyLock(14)
        assertEquals(0x12, request.commandSet)
        assertEquals(0x0a, request.commandId)
        assertArrayEquals(byteArrayOf(14), request.payload)
        assertTrue(request.decodeResponse(hex("00 01")).enabled)
        assertFalse(request.decodeResponse(hex("00 00")).enabled)
    }

    @Test fun `every truncated status trailing bytes errors and wrong keys fail`() {
        val cases = listOf(
            ReadOnlyCommands.cncStatus(9) to cnc,
            ReadOnlyCommands.enclosureStatus(16) to enclosure,
            ReadOnlyCommands.purifierStatus(7) to purifier,
            ReadOnlyCommands.laserSafetyLock(14) to hex("00 01"),
        )
        for ((query, bytes) in cases) {
            for (length in bytes.indices) {
                assertThrows(ProtocolException::class.java) { query.decodeResponse(bytes.copyOf(length)) }
            }
            assertThrows(ProtocolException::class.java) { query.decodeResponse(bytes + 0.toByte()) }
            assertThrows(ProtocolException::class.java) { query.decodeResponse(byteArrayOf(17)) }
        }
        assertThrows(ProtocolException::class.java) { ReadOnlyCommands.cncStatus(8).decodeResponse(cnc) }
        assertThrows(ProtocolException::class.java) { ReadOnlyCommands.enclosureStatus(15).decodeResponse(enclosure) }
        assertThrows(ProtocolException::class.java) { ReadOnlyCommands.purifierStatus(6).decodeResponse(purifier) }
    }

    @Test fun `non-boolean bytes and malformed enclosure array counts fail`() {
        assertThrows(ProtocolException::class.java) { ReadOnlyCommands.laserSafetyLock(14).decodeResponse(hex("00 02")) }
        assertThrows(ProtocolException::class.java) {
            ReadOnlyCommands.purifierStatus(7).decodeResponse(purifier.copyOf().also { it[3] = 255.toByte() })
        }
        assertThrows(ProtocolException::class.java) {
            ReadOnlyCommands.enclosureStatus(16).decodeResponse(enclosure.copyOf().also { it[4] = 255.toByte() })
        }
    }

    @Test fun `enclosure reports parse concatenated modules and reject malformed frames`() {
        fun record(key: Int) = payload {
            u8(0); u8(key); u8(2); u8(75); u8(3)
            repeat(3) { u8(it); u8(if (it == 1) 1 else 0) }
            u8(1); u8(25)
        }
        val first = record(7)
        val decoded = EnclosureReports.decode(first + record(8))
        assertEquals(listOf(7, 8), decoded.map { it.key })
        assertEquals(ReadOnlyCommands.enclosureStatus(7).decodeResponse(first), decoded.first())
        for (invalid in listOf(first + first, first.dropLast(1).toByteArray(), byteArrayOf(13))) {
            assertThrows(ProtocolException::class.java) { EnclosureReports.decode(invalid) }
        }
    }

    private fun hex(value: String) = value.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
