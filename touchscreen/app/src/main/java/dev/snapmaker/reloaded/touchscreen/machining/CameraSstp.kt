package dev.snapmaker.reloaded.touchscreen.machining

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream

internal enum class CameraMode { SNAPSHOT, THICKNESS, CALIBRATION, REMOTE }

/** Stock BluetoothPacketBuilder.requestCapturePhoto() and LaserCameraController.onReceive().
 * SSTP uses big-endian words, with an odd trailing byte in the low half of the sum. */
internal object CameraSstp {
    private const val MAX_BYTES = 4 * 1024 * 1024

    fun capture(input: InputStream, output: OutputStream, mode: CameraMode = CameraMode.SNAPSHOT, quality: Int = 10): ByteArray {
        require(quality in 0..255)
        val stream = DataInputStream(input.buffered())
        fun send(vararg data: Byte) {
            val sum = checksum(data)
            output.write(byteArrayOf(0xaa.toByte(), 0x55, 0, data.size.toByte(), 0, data.size.toByte(),
                (sum ushr 8).toByte(), sum.toByte()) + data)
            output.flush()
        }
        fun read(event: Int): ByteArray {
            check(stream.readUnsignedShort() == 0xaa55)
            val length = stream.readUnsignedShort()
            check(length >= 2 && stream.readUnsignedByte() == 0)
            check(stream.readUnsignedByte() == ((length ushr 8) xor (length and 255)))
            val expected = stream.readUnsignedShort()
            val frame = ByteArray(length)
            stream.readFully(frame)
            check(checksum(frame) == expected && frame[0].toInt() == event)
            return frame
        }
        fun configure(vararg data: Byte) {
            send(*data)
            check(read(data[0] + 1)[1].toInt() == 0) { "Camera rejected setting" }
        }
        try {
            when (mode) {
                CameraMode.THICKNESS -> configure(7, 0, 0, 2)
                CameraMode.CALIBRATION -> { configure(23, 0, 0); configure(11, 0, 10) }
                CameraMode.REMOTE -> configure(11, 0, quality.toByte())
                CameraMode.SNAPSHOT -> Unit
            }
            send(13, 0)
            return receive { read(14) }
        } finally {
            when (mode) {
                CameraMode.THICKNESS -> configure(7, 0, 0, 0)
                CameraMode.CALIBRATION -> configure(23, 0, 1)
                CameraMode.REMOTE, CameraMode.SNAPSHOT -> Unit
            }
        }
    }

    private fun receive(next: () -> ByteArray): ByteArray {
        val image = ByteArrayOutputStream()
        var started = false
        while (true) {
            val frame = next()
            val length = frame.size
            when (frame[1].toInt()) {
                0 -> {
                    check(!started)
                    started = true
                }
                1 -> {
                    check(started && length > 2 && image.size() + length - 2 <= MAX_BYTES)
                    image.write(frame, 2, length - 2)
                }
                2 -> {
                    check(started && image.size() > 0)
                    return image.toByteArray()
                }
                else -> error("Camera rejected capture")
            }
        }
    }

    private fun checksum(data: ByteArray): Int {
        var sum = 0
        var i = 0
        while (i + 1 < data.size) {
            sum += ((data[i].toInt() and 255) shl 8) or (data[i + 1].toInt() and 255)
            i += 2
        }
        if (i < data.size) sum += data[i].toInt() and 255
        while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
        return sum.inv() and 65535
    }
}
