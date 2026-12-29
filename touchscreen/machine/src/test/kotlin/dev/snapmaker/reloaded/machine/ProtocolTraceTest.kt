package dev.snapmaker.reloaded.machine

import dev.snapmaker.reloaded.protocol.*
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ProtocolTraceTest {
    private val frame = SacpCodec.encode(SacpFrame(2, 1, 1, 7, 1, 0x21, byteArrayOf(0)))

    @Test fun failedTransportCloseCannotBecomeASuccessfulNoOp() {
        val root = Files.createTempDirectory("protocol-trace")
        try {
            var canClose = false
            var physicallyClosed = false
            val path = root.resolve("capture.bin")
            val transport = TracedTransport.open(path, TraceSource.MACHINE) {
                object : ByteTransport {
                    override fun read(buffer: ByteArray) = -1
                    override fun write(bytes: ByteArray) { }
                    override fun close() {
                        if (!canClose) throw IOException("Transport still open")
                        physicallyClosed = true
                    }
                }
            }
            repeat(2) { assertThrows(IOException::class.java) { transport.close() } }
            assertFalse(physicallyClosed)
            assertFalse(ProtocolTraceReader.read(path) { _, _, _ -> }.closed)
            canClose = true
            transport.close()
            assertTrue(physicallyClosed)
            transport.close()
            // The failed capture ended before the eventual transport close; it stays incomplete.
            assertFalse(ProtocolTraceReader.read(path) { _, _, _ -> }.closed)
        } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }

    @Test fun rawFragmentsReplayToOriginalFramesAndSyntheticOriginIsExplicit() {
        val root = Files.createTempDirectory("protocol-trace")
        try {
            var offset = 0
            val source = object : ByteTransport {
                override fun read(buffer: ByteArray): Int {
                    if (offset == frame.size) return -1
                    val count = minOf(3, frame.size - offset)
                    frame.copyInto(buffer, endIndex = offset + count, startIndex = offset); offset += count
                    return count
                }
                override fun write(bytes: ByteArray) { }
                override fun close() { }
            }
            val path = root.resolve("capture.bin")
            TracedTransport.open(path, TraceSource.SIMULATOR) { source }.use { transport ->
                transport.write(frame)
                val buffer = ByteArray(32)
                while (transport.read(buffer) > 0) { }
            }
            val parser = SacpStreamDecoder()
            val received = mutableListOf<SacpFrame>()
            val summary = ProtocolTraceReader.read(path) { kind, _, bytes ->
                if (kind == TraceKind.RECEIVED) received += parser.feed(bytes)
            }
            assertEquals(TraceSource.SIMULATOR, summary.source)
            assertEquals(1, received.size)
            assertEquals(7, received.single().sequence)
            assertEquals(frame.size.toLong(), summary.receivedBytes)
            assertEquals(1L, summary.completedWrites)
            assertTrue(summary.closed)
            val truncated = Files.readAllBytes(path).dropLast(5).toByteArray()
            Files.write(path, truncated)
            assertFalse(ProtocolTraceReader.read(path) { _, _, _ -> }.closed)
        } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }

    @Test fun partialNativeWriteIsAnAttemptNotACompletedTransmissionAndFailedOpenClosesLog() {
        val root = Files.createTempDirectory("protocol-trace")
        try {
            val path = root.resolve("capture.bin")
            var wasClosed = false
            val source = object : ByteTransport {
                override fun read(buffer: ByteArray) = -1
                override fun write(bytes: ByteArray) { throw IOException("partial write") }
                override fun close() { wasClosed = true }
            }
            TracedTransport.open(path, TraceSource.MACHINE) { source }.use { transport ->
                assertThrows(IOException::class.java) { transport.write(frame) }
            }
            assertTrue(wasClosed)
            val summary = ProtocolTraceReader.read(path) { _, _, _ -> }
            assertEquals(frame.size.toLong(), summary.attemptedBytes)
            assertEquals(0L, summary.completedWrites)
            val failed = root.resolve("failed.bin")
            assertThrows(IOException::class.java) { TracedTransport.open(failed, TraceSource.MACHINE) { throw IOException("open failed") } }
            assertFalse(ProtocolTraceReader.read(failed) { _, _, _ -> }.closed)
        } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
}
