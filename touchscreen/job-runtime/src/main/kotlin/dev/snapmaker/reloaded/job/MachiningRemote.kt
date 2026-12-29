package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.PayloadReader

/** Only audited reads and peer-zero telemetry. Never permit arbitrary subscription targets. */
fun SacpFrame.isMachiningQuery(): Boolean {
    if (receiverId != 1 || senderId != 0 || attribute != 0) return false
    return when (commandSet) {
        1 -> when (commandId) {
            0, 1 -> payload.size == (if (commandId == 0) 4 else 2) && PayloadReader(payload).run {
                u8() in setOf(1, 0xac, 0x12, 0x15) && u8() == 0xa0 && (commandId == 1 || u16() >= 500)
            }
            7, 0x30 -> payload.contentEquals(byteArrayOf(0))
            0x20, 0x21, 0x22, 0x3b -> payload.isEmpty()
            else -> false
        }
        0x11, 0x13, 0x15, 0x17 -> commandId == 1 && payload.size == 1
        0x12 -> commandId in setOf(1, 0x0a, 0x0e) && payload.size == 1
        else -> false
    }
}
