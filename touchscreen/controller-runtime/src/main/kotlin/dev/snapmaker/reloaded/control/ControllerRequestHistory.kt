package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.protocol.SacpFrame
import java.util.BitSet

/** Native retry history belongs to the physical connection, including between workflows. */
class ControllerRequestHistory {
    data class Reply(val request: SacpFrame, val bytes: ByteArray)
    val notifications = BitSet(65536)
    val replies = mutableMapOf<Int, Reply>()

    internal fun retire(previous: Int, sequence: Int) {
        val distance = (sequence - previous) and 0xffff
        if (sequence > previous) notifications.clear(previous + 1, sequence + 1)
        else {
            notifications.clear(previous + 1, 65536)
            notifications.clear(0, sequence + 1)
        }
        replies.entries.removeAll { ((it.value.request.sequence - previous) and 0xffff) in 1..distance }
    }
}
