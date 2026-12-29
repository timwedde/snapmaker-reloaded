package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.protocol.ProtocolException
import dev.snapmaker.reloaded.protocol.readPayload
import java.util.Locale

/** A400 report_bt_mac sends a counted byte array in BluetoothMacStructure order. */
data class LaserCameraAddress(val key: Int, val address: String?) {
    companion object {
        internal fun decode(payload: ByteArray) = readPayload(payload) { reader ->
            val key = reader.u8()
            val status = reader.u8()
            val bytes = reader.array { reader.u8() }
            if (bytes.size != 6) throw ProtocolException("Invalid laser camera address length")
            val valid = status == 0 && !bytes.all { it == 0 } && !bytes.all { it == 255 }
            LaserCameraAddress(key, if (valid) bytes.joinToString(":") { "%02X".format(Locale.ROOT, it) } else null)
        }
    }
}
