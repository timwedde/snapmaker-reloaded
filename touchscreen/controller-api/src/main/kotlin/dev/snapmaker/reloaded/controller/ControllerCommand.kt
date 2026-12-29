package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.PayloadWriter
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.readPayload
import kotlin.math.floor

data class ControllerReply<T>(val result: Int, val value: T?)

/** Payload description only: this module neither opens a transport nor schedules commands. */
class ControllerCommand<T> internal constructor(
    val commandSet: Int, val commandId: Int, val payload: ByteArray,
    val completion: ControllerCompletion<T>? = null,
) {
    fun decodeImmediateResult(payload: ByteArray): Int = decodeResult(payload)
}

class ControllerCompletion<T> internal constructor(
    val commandSet: Int, val commandId: Int, private val decoder: (ByteArray) -> ControllerReply<T>,
) {
    fun decode(payload: ByteArray): ControllerReply<T> = decoder(payload)
    /** Incoming controller request gets its own sequence, independent of the initiating command. */
    fun acknowledge(request: SacpFrame): SacpFrame {
        require(request.attribute == 0 && request.commandSet == commandSet && request.commandId == commandId)
        return SacpFrame(request.senderId, request.receiverId, 1, request.sequence, commandSet, commandId, byteArrayOf(0))
    }
}

/** Signed int32 thousandths. Conversion rejects overflow instead of saturating. */
data class FixedPoint(val milliunits: Int) {
    val units: Double get() = milliunits / 1000.0
    companion object {
        fun fromUnits(value: Double): FixedPoint {
            require(value.isFinite()) { "Nonfinite fixed-point value" }
            val scaled = value * 1000.0
            require(scaled >= Int.MIN_VALUE.toDouble() && scaled <= Int.MAX_VALUE.toDouble()) { "Fixed-point overflow" }
            // Stock FloatProp uses Math.round, including ties toward positive infinity.
            return FixedPoint(floor(scaled + 0.5).toInt())
        }
        fun wholeUnits(value: Int): FixedPoint = FixedPoint(Math.multiplyExact(value, 1000))
    }
}

/** Strict response-bearing query description; intentionally separate from effectful commands. */
class ControllerQuery<T> internal constructor(
    val commandSet: Int, val commandId: Int,
    val payload: ByteArray, private val decode: (ByteArray) -> T,
) {
    fun decodeResponse(bytes: ByteArray): T = decode(bytes)
}

internal fun decodeResult(bytes: ByteArray): Int = readPayload(bytes) { it.u8() }
internal fun resultCompletion(set: Int, id: Int) = ControllerCompletion<Unit>(set, id) { bytes ->
    val result = decodeResult(bytes); ControllerReply(result, if (result == 0) Unit else null)
}
internal fun command(set: Int, id: Int, payload: ByteArray) = ControllerCommand<Unit>(set, id, payload)
internal fun <T> controllerQuery(
    set: Int,
    id: Int,
    payload: ByteArray,
    decodeSuccess: (dev.snapmaker.reloaded.protocol.PayloadReader) -> T,
): ControllerQuery<ControllerReply<T>> = ControllerQuery(set, id, payload) { bytes ->
    readPayload(bytes) { reader ->
        val result = reader.u8()
        ControllerReply(result, if (result == 0) decodeSuccess(reader) else null)
    }
}
internal fun PayloadWriter.fixed(value: FixedPoint) = i32(value.milliunits)
