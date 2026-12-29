package dev.snapmaker.reloaded.firmware

import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import dev.snapmaker.reloaded.protocol.payload
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.time.TestTimeSource
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ControllerFlasherTest {
    @get:Rule val folder = TemporaryFolder()
    private val body = ByteBuffer.allocate(4017).order(ByteOrder.LITTLE_ENDIAN).apply {
        putInt(0x2001ffd8); putInt(0x08010101)
        while (hasRemaining()) put((position() * 31).toByte())
    }.array()
    private val image = ByteBuffer.allocate(256 + body.size).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("snapmaker update.bin".toByteArray())
        position(21); put(1); putShort(2)
        position(29); put("V2.3.4".toByteArray())
        putInt(83, body.size)
        putInt(87, FirmwareBundleReader.complementChecksum(body).toInt())
        putInt(91, 0x08010000)
        putInt(97, FirmwareBundleReader.complementChecksum(array().copyOf(97)).toInt())
        position(256); put(body)
    }.array()
    private val running = ProductInfo(3, 1, 555, "V2.3.3-1210", "TEST")
    private val loader = running.copy(hardwareVersion = 255, firmwareVersion = "v1.0.0-boot")
    private val prepared by lazy { ControllerFlasher.prepareSigned(bundle, "V2.3.4", hash) }
    private val hash = MessageDigest.getInstance("SHA-256").digest(image).toHexString()
    private val bundle by lazy {
        val bytes = ByteBuffer.allocate(48 + image.size).apply {
            putShort(48); put("SM3_V2.3.4_20261228".toByteArray())
            position(38); put(1); put(0); putInt(48); putInt(image.size); put(image)
        }.array()
        Files.write(folder.newFile().toPath(), bytes)
    }

    /** Independent peer using raw protocol frames, including a split 01:21 ACK and coalesced requests. */
    private class Port(val boot: Boolean = false, val model: Int = 3, val respond: Port.(SacpFrame) -> Unit) : ByteTransport {
        private val rx = ArrayDeque<Byte>()
        var starts = 0
        val clock = TestTimeSource()
        var finished = false
        override fun close() = Unit
        override fun read(buffer: ByteArray): Int {
            if (rx.isEmpty()) {
                if (!finished) return -1
                clock += 2.seconds
                return 0
            }
            return minOf(rx.size, if (starts == 0) 4 else buffer.size).also { size ->
                repeat(size) { buffer[it] = rx.removeFirst() }
            }
        }
        fun queue(frame: SacpFrame) { rx.addAll(SacpCodec.encode(frame).asList()) }
        fun request(index: Int, sequence: Int) = queue(SacpFrame(2, 1, 0, sequence, 0xad, 2,
            payload { u32(index.toLong()); u16(2000) }))
        override fun write(bytes: ByteArray) {
            val frame = SacpStreamDecoder(2048).feed(bytes).single()
            assertEquals(1, frame.receiverId)
            assertEquals(2, frame.senderId)
            if (frame.commandSet == 1) {
                assertEquals(0x21, frame.commandId)
                queue(SacpFrame(2, 1, 1, frame.sequence, 1, 0x21, payload {
                    u8(0); u8(model); u8(if (boot) 255 else 1); u32(555)
                    string(if (boot) "v1.0.0-boot" else "V2.3.3-1210"); string("TEST")
                }))
            } else {
                assertEquals(0xad, frame.commandSet)
                if (frame.commandId == 1) starts++
                respond(frame)
            }
        }
        fun acknowledge(frame: SacpFrame, code: Int = 0) =
            queue(SacpFrame(2, 1, 1, frame.sequence, 0xad, 1, byteArrayOf(code.toByte())))
    }

    @Test fun applicationTransfersVerifiedSnapshotAndAcknowledgesFinishRetry() {
        val progress = mutableListOf<Int>()
        val offsets = listOf(0, 0, 2000, 4000)
        var sent = 0
        var receipts = 0
        val peer = Port { frame ->
            when (frame.commandId) {
                1 -> {
                    assertEquals(0, frame.attribute)
                    assertArrayEquals(byteArrayOf(0, 1) + image.copyOf(256), frame.payload)
                    Files.delete(bundle) // no future reads of mutable storage after START
                    acknowledge(frame)
                    request(0, 254)
                }
                2 -> {
                    assertEquals(1, frame.attribute)
                    assertEquals((254 + sent) and 255, frame.sequence)
                    val index = offsets[sent++]
                    val expected = body.copyOfRange(index, minOf(index + 2000, body.size))
                    assertArrayEquals(payload { u8(0); u32(index.toLong()); bytes(expected) }, frame.payload)
                    if (sent < offsets.size) request(offsets[sent], (254 + sent) and 255)
                    else queue(SacpFrame(2, 1, 0, 2, 0xad, 3, byteArrayOf(0)))
                }
                3 -> {
                    assertEquals(1, frame.attribute)
                    assertArrayEquals(byteArrayOf(0), frame.payload)
                    assertEquals(2 + receipts++, frame.sequence)
                    if (receipts == 1) queue(SacpFrame(2, 1, 0, 3, 0xad, 3, byteArrayOf(0))) else finished = true
                }
                else -> fail()
            }
        }
        ControllerFlasher.flash(peer, prepared, running, clock = peer.clock, onProgress = progress::add)
        assertEquals(1, peer.starts)
        assertEquals(2, receipts)
        assertEquals(listOf(0, 49, 99, 100), progress)
    }

    @Test fun checksumValidUnsignedApplicationCannotMasqueradeAsStockRecovery() {
        val bytes = Files.readAllBytes(bundle)
        "Artisan_V2.8.0_20260210".encodeToByteArray().copyInto(bytes, 2)
        "V2.3.3".encodeToByteArray().copyInto(bytes, 48 + 29)
        val checksum = FirmwareBundleReader.complementChecksum(bytes.copyOfRange(48, 48 + 97))
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(48 + 97, checksum.toInt())
        Files.write(bundle, bytes)
        assertNotNull(FirmwareBundleReader.inspect(bundle).payloads.single().controller)
        assertThrows(IllegalArgumentException::class.java) {
            ControllerFlasher.prepareStock(FirmwareFiles(bundle.parent), bundle, {}, {})
        }
    }

    @Test fun recoveryRequiresExactIdentityAndPinnedImageBeforeErase() {
        val application = Port { fail("Unexpected dispatch") }
        val boot = Port(boot = true) { fail("Unexpected dispatch") }
        val wrongModel = Port(model = 4) { fail("Unexpected dispatch") }
        assertThrows(IllegalStateException::class.java) { ControllerFlasher.flash(application, prepared, loader) }
        assertThrows(IllegalStateException::class.java) { ControllerFlasher.flash(boot, prepared, running) }
        assertThrows(IllegalStateException::class.java) { ControllerFlasher.flash(wrongModel, prepared, running) }
        assertThrows(IllegalStateException::class.java) { ControllerFlasher.flash(boot, prepared, loader.copy(serialNumber = 556)) }
        assertThrows(IllegalStateException::class.java) {
            ControllerFlasher.flash(application, prepared, running.copy(firmwareVersion = "V3.2.2"))
        }
        assertThrows(IllegalArgumentException::class.java) { ControllerFlasher.prepareSigned(bundle, "V2.3.5", hash) }
        assertThrows(IllegalArgumentException::class.java) { ControllerFlasher.prepareSigned(bundle, "V2.3.4", "0".repeat(64)) }
    }

    @Test fun recoveryStartsAtZeroAndInterruptionDoesNotRetryOrReportSuccess() {
        val peer = Port(boot = true) { frame ->
            if (frame.commandId == 1) { acknowledge(frame); request(0, 7) }
            else assertEquals(0, ByteBuffer.wrap(frame.payload).order(ByteOrder.LITTLE_ENDIAN).getInt(1))
        }
        val progress = mutableListOf<Int>()
        assertThrows(EOFException::class.java) {
            ControllerFlasher.flash(peer, prepared, loader, onProgress = progress::add)
        }
        assertEquals(1, peer.starts)
        assertEquals(listOf(0), progress)
    }

    @Test fun rejectNackBadOffsetsPrematureFinishAndReportedErrors() {
        for (error in listOf("nack", "gap", "early", "checksum", "timeout")) {
            val peer = Port { frame ->
                if (frame.commandId == 1) {
                    acknowledge(frame, if (error == "nack") 4 else 0)
                    when (error) {
                        "gap" -> request(2000, 33)
                        "early" -> queue(SacpFrame(2, 1, 0, 33, 0xad, 3, byteArrayOf(0)))
                        "checksum" -> queue(SacpFrame(2, 1, 0, 33, 0xad, 3, byteArrayOf(6)))
                        "timeout" -> queue(SacpFrame(2, 1, 0, 33, 0xad, 0x10, byteArrayOf(8)))
                    }
                } else {
                    assertEquals("checksum", error)
                    assertEquals(3, frame.commandId)
                    assertArrayEquals(byteArrayOf(0), frame.payload)
                    finished = true
                }
            }
            val expected: Class<out RuntimeException> =
                if (error == "gap") IllegalArgumentException::class.java else IllegalStateException::class.java
            assertThrows(expected) {
                ControllerFlasher.flash(peer, prepared, running)
            }
            assertEquals(error == "checksum", peer.finished)
            assertEquals(1, peer.starts)
        }
    }
}
