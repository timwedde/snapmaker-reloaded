package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.protocol.*

/** Limits come from the stock A400 adjustment screens; wire values are signed int16. */
enum class PrintAdjustment(val setCommand: Int, val getCommand: Int, val operatorRange: IntRange) {
    FEEDRATE(0x0e, 0x0f, 10..500), FLOW(0x10, 0x11, 10..200),
}
data class PercentSetting(val moduleKey: Int, val extruder: Int, val percent: Int)
data class PercentReply(val result: Int, val values: List<Int>?)

object JobTuningWire {
    fun set(moduleKey: Int, extruder: Int, percent: Int): ByteArray {
        require(extruder in 0..1)
        return payload { u8(moduleKey); u8(extruder); i16(percent) }
    }
    fun decodeSet(bytes: ByteArray): PercentSetting = readPayload(bytes) { PercentSetting(it.u8(), it.u8(), it.i16()) }
    fun get(moduleKey: Int, kind: PrintAdjustment): ByteArray = payload {
        u8(moduleKey)
        // Stock flow query includes a selector, though the handler returns both extruders.
        if (kind == PrintAdjustment.FLOW) u8(0)
    }
    fun reply(moduleKey: Int, values: List<Int>): ByteArray = payload {
        u8(0); u8(moduleKey); u8(values.size); values.forEach(::i16)
    }
    fun decodeReply(bytes: ByteArray, moduleKey: Int): PercentReply = readPayload(bytes) { reader ->
        val result = reader.u8()
        if (result == 0 || bytes.size == 2) {
            if (reader.u8() != moduleKey) throw ProtocolException("Percentage reply module mismatch")
        }
        PercentReply(result, if (result == 0) reader.array { reader.i16() } else null)
    }
}
