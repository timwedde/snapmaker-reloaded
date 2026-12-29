package dev.snapmaker.reloaded.protocol

data class MachineFault(val level: Int, val owner: Int, val code: Int)
data class FaultInventory(val faults: List<MachineFault>, val restrictions: List<Int>)
sealed interface FaultNotification {
    val restrictions: List<Int>
    data class Raised(val fault: MachineFault, override val restrictions: List<Int>) : FaultNotification
    data class Cleared(val faults: List<MachineFault>, override val restrictions: List<Int>) : FaultNotification
}

/** SystemService set04 request bodies. Receipt acknowledgement never clears a controller fault. */
object FaultNotifications {
    // Stock ignores the selector and cannot echo it (at most 128 faults).
    const val INVENTORY_VERSION = 0xf1
    // Stock reserves the correct number of bytes, but overwrites the first ban
    // and may leave the last byte uninitialized. Identify framing only, never decode bans.
    fun hasStockLayout(payload: ByteArray): Boolean {
        if (payload.size < 3 || payload[0] != 0.toByte()) return false
        val count = payload[1].toInt() and 0xff
        val bans = 2 + count * 4
        return count <= 128 && bans < payload.size && (payload[bans].toInt() and 0xff) == payload.size - bans - 1
    }

    fun inventory() = ReadOnlyRequest(4, 2, byteArrayOf(INVENTORY_VERSION.toByte())) { reader ->
        if (reader.u8() != INVENTORY_VERSION) throw ProtocolException("Unversioned fault inventory")
        val faults = reader.array { MachineFault(reader.u8(), reader.u16(), reader.u8()) }
        val restrictions = reader.array { reader.u8() }
        if (faults.size > 128 || faults.any { it.owner == 0xffff || it.level > 1 } ||
            faults.distinctBy { it.owner to it.code }.size != faults.size ||
            restrictions.any { it >= 32 } || restrictions.zipWithNext().any { (a, b) -> a >= b })
            throw ProtocolException("Invalid fault inventory")
        FaultInventory(faults, restrictions)
    }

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
