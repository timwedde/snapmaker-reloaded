package dev.snapmaker.reloaded.touchscreen

import androidx.annotation.StringRes
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.MachineSession
import dev.snapmaker.reloaded.serial.SerialPort

object Connections {
    const val simulated = false
    data class Profile(@StringRes val title: Int, val open: () -> ByteTransport)

    val profiles = listOf(Profile(R.string.connection_artisan) {
        val port = SerialPort.open("/dev/ttyMSM2")
        object : ByteTransport {
            override fun read(buffer: ByteArray) = port.read(buffer, MachineSession.REQUEST_TIMEOUT_MS.toInt())
            override fun write(bytes: ByteArray) = port.write(bytes)
            override fun close() = port.close()
        }
    })
}
