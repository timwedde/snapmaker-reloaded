package dev.snapmaker.reloaded.firmware

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class FirmwareBundleTest {
    @Test fun packedControllerFieldsAndOddByteChecksumMatchSource() {
        assertEquals(0xfffffefaL, FirmwareBundleReader.complementChecksum(byteArrayOf(1, 2, 3)))
        withBundle(bundle()) { bytes, path ->
            val result = FirmwareBundleReader.inspect(path)
            assertEquals("Artisan_test", result.version)
            assertEquals(3L, result.payloads.single().controller!!.bodyLength)
            assertEquals("V2.3.3", result.payloads.single().controller!!.version)
            assertEquals(0x08010000L, result.payloads.single().controller!!.runAddress)
            bytes[bytes.lastIndex] = 4
            Files.write(path, bytes)
            assertThrows(IllegalArgumentException::class.java) { FirmwareBundleReader.inspect(path) }
        }
    }

    @Test fun truncatedOverlappingAndDuplicatePayloadsAreRejectedBeforeReadingBodies() {
        val original = bundle()
        val malformed = listOf(original.copyOf(20), original.copyOf(original.size - 1),
            original.copyOf().also { ByteBuffer.wrap(it).putInt(40, 0) },
            original.copyOf().also { ByteBuffer.wrap(it).putInt(44, -1) },
            original.copyOf().also { it[38] = 2 },
            ByteArray(60).also {
                val b = ByteBuffer.wrap(it); b.putShort(57); b.position(38); b.put(2)
                b.put(3); b.putInt(57); b.putInt(1); b.put(3); b.putInt(58); b.putInt(1)
            })
        for (bytes in malformed) withBundle(bytes) { _, path ->
            assertThrows(IllegalArgumentException::class.java) { FirmwareBundleReader.inspect(path) }
        }
    }

    @Test fun headerChecksumTargetAndCancellationAreEnforced() {
        for (offset in listOf(48 + 21, 48 + 22, 48 + 91, 48 + 97)) {
            withBundle(bundle().also { it[offset] = (it[offset].toInt() xor 1).toByte() }) { _, path ->
                assertThrows(IllegalArgumentException::class.java) { FirmwareBundleReader.inspect(path) }
            }
        }
        withBundle(bundle()) { _, path ->
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                FirmwareBundleReader.inspect(path) { throw java.util.concurrent.CancellationException() }
            }
        }
    }

    @Test fun usbSelectionRejectsEscapesAndRechecksReplacedFiles() {
        val volume = Files.createTempDirectory("firmware-usb").toRealPath()
        try {
            val folder = Files.createDirectory(volume.resolve("updates"))
            val image = Files.write(folder.resolve("artisan.BIN"), bundle())
            Files.createFile(folder.resolve("print.gcode"))
            Files.createFile(folder.resolve(".hidden.bin"))
            Files.createSymbolicLink(volume.resolve("escape"), volume.parent)
            val files = FirmwareFiles(volume)
            assertEquals(listOf(FirmwareFile(folder, true)), files.list())
            assertEquals(listOf(FirmwareFile(image, false)), files.list(folder))
            assertThrows(IllegalArgumentException::class.java) { files.list(volume.parent) }
            Files.delete(image)
            Files.createSymbolicLink(image, volume.parent)
            assertThrows(IllegalArgumentException::class.java) { files.inspect(image, {}) {} }
        } finally { Files.walk(volume).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) } }
    }

    @Test fun inspectionCompletesOnlyAfterChecksumValidation() {
        withBundle(bundle()) { bytes, path ->
            val progress = mutableListOf<Int>()
            FirmwareBundleReader.inspect(path, onProgress = { progress.add(it) })
            assertEquals(0, progress.first())
            assertEquals(100, progress.last())
            assertTrue(progress.zipWithNext().all { (a, b) -> a < b })
            bytes[bytes.lastIndex] = 4
            Files.write(path, bytes)
            progress.clear()
            assertThrows(IllegalArgumentException::class.java) {
                FirmwareBundleReader.inspect(path, onProgress = { progress.add(it) })
            }
            assertFalse(100 in progress)
        }
    }

    private fun bundle(): ByteArray {
        val controller = ByteBuffer.allocate(259).order(ByteOrder.LITTLE_ENDIAN)
        controller.put("snapmaker update.bin".toByteArray())
        controller.position(21); controller.put(1); controller.putShort(2)
        controller.position(29); controller.put("V2.3.3".toByteArray())
        controller.position(61); controller.put("2026-02-10".toByteArray())
        controller.putInt(83, 3); controller.putInt(87, 0xfffffefa.toInt()); controller.putInt(91, 0x08010000)
        // Fixture construction mirrors only the known header checksum algorithm, separately golden-tested above.
        controller.putInt(97, FirmwareBundleReader.complementChecksum(controller.array().copyOf(97)).toInt())
        controller.position(256); controller.put(byteArrayOf(1, 2, 3))
        val bundle = ByteBuffer.allocate(48 + controller.capacity())
        bundle.putShort(48); bundle.put("Artisan_test".toByteArray())
        bundle.position(38); bundle.put(1); bundle.put(0); bundle.putInt(48); bundle.putInt(controller.capacity())
        bundle.put(controller.array())
        return bundle.array()
    }
    private fun withBundle(bytes: ByteArray, block: (ByteArray, java.nio.file.Path) -> Unit) {
        val file = Files.createTempFile("artisan-firmware", ".bin")
        try { Files.write(file, bytes); block(bytes, file) } finally { Files.delete(file) }
    }
}
