package dev.snapmaker.reloaded.protocol

data class MachineFault(val level: Int, val owner: Int, val code: Int)
sealed interface FaultNotification {
    val restrictions: List<Int>
    data class Raised(val fault: MachineFault, override val restrictions: List<Int>) : FaultNotification
    data class Cleared(val faults: List<MachineFault>, override val restrictions: List<Int>) : FaultNotification
}

/** SystemService set04 request bodies. Receipt acknowledgement never clears a controller fault. */
object FaultNotifications {
    fun matches(frame: SacpFrame): Boolean = frame.receiverId == 2 && frame.senderId == 1 &&
        frame.attribute == 0 && frame.commandSet == 4 && frame.commandId in 0..1

    fun decode(frame: SacpFrame): FaultNotification {
        require(matches(frame))
        val reader = PayloadReader(frame.payload)
        fun fault() = MachineFault(reader.u8(), reader.u16(), reader.u8())
        val event = when (frame.commandId) {
            0 -> FaultNotification.Raised(fault(), reader.array { reader.u8() })
            else -> FaultNotification.Cleared(reader.array { fault() }, reader.array { reader.u8() })
        }
        reader.finish()
        return event
    }
    fun acknowledge(frame: SacpFrame): SacpFrame {
        require(matches(frame))
        return SacpFrame(1, 2, 1, frame.sequence, frame.commandSet, frame.commandId, byteArrayOf(0))
    }
    fun apply(current: List<MachineFault>, event: FaultNotification): List<MachineFault> = when (event) {
        is FaultNotification.Raised -> current.filterNot { it.owner == event.fault.owner && it.code == event.fault.code } + event.fault
        is FaultNotification.Cleared -> current.filterNot { existing -> event.faults.any { it.owner == existing.owner && it.code == existing.code } }
    }
}
