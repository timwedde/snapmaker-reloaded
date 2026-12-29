package dev.snapmaker.reloaded.serial

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Explicitly opened 8N1 serial connection. Never changes permissions or invokes root.
 * The advisory lock coordinates instances of this transport, not the stock touchscreen app.
 */
class SerialPort private constructor(handle: Long) : Closeable {
    private val handle = AtomicLong(handle)

    /** Returns bytes read, or zero on timeout. Close interrupts a pending read with IOException. */
    fun read(buffer: ByteArray, timeoutMs: Int): Int {
        require(buffer.isNotEmpty()) { "Read buffer must not be empty" }
        require(timeoutMs >= 0) { "Timeout must not be negative" }
        return nativeRead(openHandle(), buffer, timeoutMs)
    }

    /** Writes the complete frame. Close cancels a write if the device stops accepting data. */
    fun write(frame: ByteArray) {
        require(frame.isNotEmpty()) { "Frame must not be empty" }
        nativeWrite(openHandle(), frame)
    }

    override fun close() {
        val previous = handle.getAndSet(0)
        if (previous != 0L) nativeClose(previous)
    }

    private fun openHandle(): Long = handle.get().also {
        if (it == 0L) throw IOException("Serial port is closed")
    }

    private external fun nativeRead(handle: Long, buffer: ByteArray, timeoutMs: Int): Int
    private external fun nativeWrite(handle: Long, frame: ByteArray)
    private external fun nativeClose(handle: Long)

    companion object {
        init { System.loadLibrary("artisan_serial") }

        fun open(path: String, baud: Int = 115200): SerialPort {
            require(path.startsWith("/") && !path.contains('\u0000')) { "An absolute device path is required" }
            require(baud == 115200) { "Only 115200 baud is supported" }
            return SerialPort(nativeOpen(path, baud))
        }

        @JvmStatic private external fun nativeOpen(path: String, baud: Int): Long
    }
}
