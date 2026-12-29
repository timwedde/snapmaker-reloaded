package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.protocol.SacpFrame
import java.util.BitSet

internal fun BitSet.clearSequenceRange(previous: Int, sequence: Int) {
    if (sequence > previous) clear(previous + 1, sequence + 1)
    else {
        clear(previous + 1, 65536)
        clear(0, sequence + 1)
    }
}

/** Native retry history belongs to the physical connection, including between workflows. */
class ControllerRequestHistory {
    data class Reply(val request: SacpFrame, val bytes: ByteArray)
    val notifications = BitSet(65536)
    val replies = mutableMapOf<Int, Reply>()

    internal fun retire(previous: Int, sequence: Int) {
        val distance = (sequence - previous) and 0xffff
        notifications.clearSequenceRange(previous, sequence)
        replies.entries.removeAll { ((it.value.request.sequence - previous) and 0xffff) in 1..distance }
    }
}
