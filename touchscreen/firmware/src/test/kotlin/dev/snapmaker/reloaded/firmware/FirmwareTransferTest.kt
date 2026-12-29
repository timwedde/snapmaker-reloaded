package dev.snapmaker.reloaded.firmware

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class FirmwareTransferTest {
    @Test fun requestVectorKeepsUnsignedByteIndexAndSequence() {
        val request = FirmwareTransfer.decodeChunkRequest(65535, byteArrayOf(0x78, 0x56, 0x34, 0x92.toByte(), 0xd0.toByte(), 7))
        assertEquals(0x92345678L, request.index)
        assertEquals(2000, request.maxSpace)
        assertEquals(65535, request.sequence)
        assertThrows(IllegalArgumentException::class.java) { FirmwareTransfer.decodeChunkRequest(0, ByteArray(5)) }
        assertThrows(IllegalArgumentException::class.java) { FirmwareTransfer.decodeChunkRequest(65536, ByteArray(6)) }
    }

    @Test fun fileChunksSkipInnerHeaderClipTailAndEchoRequestSequence() {
        withController { supplier, header, body, _ ->
            val start = supplier.startRequest(42)
            assertEquals(0, start.attribute)
            assertArrayEquals(byteArrayOf(0, 1) + header, start.payload)
            val first = supplier.chunkResponse(FirmwareChunkRequest(65535, 0, 2000))
            assertEquals(65535, first.sequence)
            assertEquals(1, first.attribute)
            assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0xd0.toByte(), 7) + body.copyOf(2000), first.payload)
            val tail = supplier.chunkResponse(FirmwareChunkRequest(0, 2000, 2000))
            assertArrayEquals(byteArrayOf(0, 0xd0.toByte(), 7, 0, 0, 3, 0) + body.copyOfRange(2000, 2003), tail.payload)
            // Supplier has no cursor: a repeated request returns identical bytes after the tail.
            assertArrayEquals(first.payload, supplier.chunkResponse(FirmwareChunkRequest(65535, 0, 2000)).payload)
            assertArrayEquals(byteArrayOf(1), supplier.chunkResponse(FirmwareChunkRequest(1, 2003, 2000)).payload)
            assertArrayEquals(byteArrayOf(1), supplier.chunkResponse(FirmwareChunkRequest(2, 0xffffffffL, 2000)).payload)
            // Stock accepts zero capacity before EOF; do not invent a minimum or pad the body.
            assertArrayEquals(byteArrayOf(0, 1, 0, 0, 0, 0, 0),
                supplier.chunkResponse(FirmwareChunkRequest(3, 1, 0)).payload)
        }
    }

    @Test fun finishFailureStillGetsReceiptAckAndTruncatedFileFails() {
        assertEquals(255, FirmwareTransfer.decodeFinishResult(byteArrayOf(0xff.toByte())))
        val ack = FirmwareTransfer.finishAcknowledgement(1234)
        assertEquals(1234, ack.sequence)
        assertEquals(1, ack.attribute)
        assertArrayEquals(byteArrayOf(0), ack.payload)
        assertThrows(IllegalArgumentException::class.java) { FirmwareTransfer.decodeFinishResult(byteArrayOf()) }
        withController { supplier, _, _, path ->
            Files.newByteChannel(path, java.nio.file.StandardOpenOption.WRITE).use { it.truncate(300) }
            assertThrows(IllegalArgumentException::class.java) { supplier.chunkResponse(FirmwareChunkRequest(0, 0, 2000)) }
        }
    }

    private fun withController(block: (FirmwareChunkSupplier, ByteArray, ByteArray, java.nio.file.Path) -> Unit) {
        val body = ByteArray(2003) { (it * 31 + 7).toByte() }
        val header = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        header.put("snapmaker update.bin".toByteArray())
        header.put(21, 1); header.putShort(22, 2)
        header.putInt(83, body.size)
        header.putInt(87, FirmwareBundleReader.complementChecksum(body).toInt())
        header.putInt(91, 0x08010000)
        header.putInt(97, FirmwareBundleReader.complementChecksum(header.array().copyOf(97)).toInt())
        // Nonzero outer offset and another payload expose accidental reads from the outer header or next entry.
        val bundle = ByteBuffer.allocate(57 + 256 + body.size + 4)
        bundle.putShort(57); bundle.position(38); bundle.put(2)
        bundle.put(0); bundle.putInt(57); bundle.putInt(256 + body.size)
        bundle.put(9); bundle.putInt(57 + 256 + body.size); bundle.putInt(4)
        bundle.put(header.array()); bundle.put(body); bundle.putInt(-1)
        val path = Files.createTempFile("artisan-transfer", ".bin")
        try {
            Files.write(path, bundle.array())
            val inspected = FirmwareBundleReader.inspect(path).payloads.first()
            block(FirmwareChunkSupplier(path, inspected), header.array(), body, path)
        } finally { Files.delete(path) }
    }
}
