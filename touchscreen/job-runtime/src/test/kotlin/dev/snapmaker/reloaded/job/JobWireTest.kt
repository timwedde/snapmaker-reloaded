package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.jobs.GcodeBatch
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.protocol.ProtocolException
import dev.snapmaker.reloaded.protocol.SacpFrame
import org.junit.Assert.*
import org.junit.Test

class JobWireTest {
    private val md5 = "0123456789abcdef0123456789abcdef"
    private fun identity(name: String) = JobIdentity(name, WorkType.FDM, md5, "", 0, 0)

    @Test fun startUsesTextualMd5AndUtf8ByteLengthInSourceFieldOrder() {
        val expected = byteArrayOf(32, 0) + md5.toByteArray() + byteArrayOf(8, 0) + "ä.gcode".toByteArray() + byteArrayOf(0)
        assertArrayEquals(expected, JobWire.start(identity("ä.gcode")).payload)
        assertEquals(StartJob(md5, "ä.gcode", 0), JobWire.decodeStart(expected))
        assertArrayEquals(expected.copyOf(expected.size - 1), JobWire.recover(identity("ä.gcode")).payload)
        assertThrows(IllegalArgumentException::class.java) { JobWire.start(identity("ä".repeat(64))) }
        assertThrows(IllegalArgumentException::class.java) { JobWire.start(identity("bad\u0000.gcode")) }
    }

    @Test fun packedBatchVectorsKeepUnsignedLinesAndEofUnderflow() {
        val request = byteArrayOf(0x78, 0x56, 0x34, 0xf2.toByte(), 0xff.toByte(), 1)
        assertEquals(BatchRequest(0xf2345678L, 511), JobWire.decodeBatchRequest(request))
        assertArrayEquals(request, JobWire.batchRequest(0xf2345678L, 511))
        val normal = byteArrayOf(0, 2, 0, 0, 0, 3, 0, 0, 0, 5, 0, 71, 48, 10, 59, 10)
        assertArrayEquals(normal, JobWire.batchResponse(GcodeBatch(2, 3, "G0\n;\n".toByteArray(), false)))
        val eof = byteArrayOf(201.toByte(), 0, 0, 0, 0, -1, -1, -1, -1, 0, 0)
        assertArrayEquals(eof, JobWire.batchResponse(GcodeBatch(0, -1, byteArrayOf(), true)))
        assertEquals(-1L, JobWire.decodeBatchResponse(eof).endLineInclusive)
        assertThrows(IllegalArgumentException::class.java) { JobWire.batchResponse(GcodeBatch(2, 3, "G0\n".toByteArray(), false)) }
        assertThrows(IllegalArgumentException::class.java) { JobWire.batchResponse(GcodeBatch(2, 1, byteArrayOf(), false)) }
    }

    @Test fun parserRejectsMalformedPackedFieldsAndPreservesUnknownResults() {
        assertEquals(247, JobWire.decodeCompletion(byteArrayOf(247.toByte())))
        listOf(byteArrayOf(), byteArrayOf(0, 1)).forEach {
            assertThrows(ProtocolException::class.java) { JobWire.immediateResult(it) }
        }
        val batch = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 71)
        assertThrows(ProtocolException::class.java) { JobWire.decodeBatchResponse(batch) }
        assertThrows(ProtocolException::class.java) { JobWire.decodeBatchRequest(byteArrayOf(0, 0, 0, 0, 0, 0)) }
        val badUtf8 = byteArrayOf(32, 0) + md5.toByteArray() + byteArrayOf(1, 0, 0xc3.toByte(), 0)
        assertThrows(ProtocolException::class.java) { JobWire.decodeStart(badUtf8) }
    }

    @Test fun recoverySourceVectorHasNoTypeAndConsumedLinesIsSeparate() {
        val recovery = byteArrayOf(0, 32, 0) + md5.toByteArray() + byteArrayOf(1, 0, 120)
        assertEquals(RecoveryInfo(0, md5, "x"), JobWire.decodeRecoveryInfo(recovery))
        assertArrayEquals(recovery, JobWire.recoveryInfoResponse(0, md5, "x"))
        assertEquals(RecoveryInfo(208, null, null), JobWire.decodeRecoveryInfo(byteArrayOf(208.toByte())))
        assertThrows(ProtocolException::class.java) { JobWire.decodeRecoveryInfo(recovery + byteArrayOf(0)) }
        val progress = byteArrayOf(0, 0xfe.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte())
        assertEquals(ConsumedLines(0, 0xfffffffeL), JobWire.decodeConsumedLines(progress))
        assertArrayEquals(progress, JobWire.consumedLines(0xfffffffeL))
    }

    @Test fun controllerCompletionAckPreservesItsSequenceAndDirection() {
        val request = SacpFrame(2, 1, 0, 0xabcd, 0xac, 0x14, byteArrayOf(0))
        val ack = JobWire.responseFrame(request)
        assertEquals(1, ack.receiverId); assertEquals(2, ack.senderId)
        assertEquals(1, ack.attribute); assertEquals(0xabcd, ack.sequence)
        assertEquals(0x14, ack.commandId); assertArrayEquals(byteArrayOf(0), ack.payload)
        assertThrows(IllegalArgumentException::class.java) { JobWire.responseFrame(ack) }
    }
}
