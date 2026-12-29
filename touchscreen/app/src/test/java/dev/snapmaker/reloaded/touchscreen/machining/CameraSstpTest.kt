package dev.snapmaker.reloaded.touchscreen.machining

import java.io.ByteArrayOutputStream
import java.io.EOFException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CameraSstpTest {
    private val start = "aa5500020002f1ff0e00"
    private val chunk = "aa5500050005f2240e01ffd801"
    private val end = "aa5500020002f1fd0e02"
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun assemblesOddAndEvenPayloadsAndOnlyRequestsOnePhoto() {
        val output = ByteArrayOutputStream()
        val input = bytes(start + chunk + "aa5500040004f2240e01ffd9" + end).inputStream()
        assertArrayEquals(bytes("ffd801ffd9"), CameraSstp.capture(input, output))
        assertArrayEquals(bytes("aa5500020002f2ff0d00"), output.toByteArray())
    }

    @Test fun thicknessUsesManualExposureAndRestoresAutoOnRejectedCapture() {
        val exposureAck = "aa5500020002f7ff0800"
        val output = ByteArrayOutputStream()
        val rejected = "aa5500020002f1000eff"
        assertThrows(IllegalStateException::class.java) {
            CameraSstp.capture(bytes(exposureAck + rejected + exposureAck).inputStream(), output, CameraMode.THICKNESS)
        }
        assertArrayEquals(bytes("aa5500040004f8fd07000002" + "aa5500020002f2ff0d00" +
            "aa5500040004f8ff07000000"), output.toByteArray())
    }

    @Test fun rejectsIncompleteCorruptOrOutOfOrderPhotos() {
        for (frame in listOf(chunk, start + end, start + start, start + "aa5500020002f1000eff",
            start + chunk.replace("ffd8", "ffd9"), start + chunk.replace("0005f2", "0004f2"))) {
            assertThrows(IllegalStateException::class.java) {
                CameraSstp.capture(bytes(frame).inputStream(), ByteArrayOutputStream())
            }
        }
        assertThrows(EOFException::class.java) {
            CameraSstp.capture(bytes(start + chunk.dropLast(2)).inputStream(), ByteArrayOutputStream())
        }
    }
}
