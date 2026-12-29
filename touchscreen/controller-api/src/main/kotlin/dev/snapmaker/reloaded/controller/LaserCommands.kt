package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ProtocolException
import dev.snapmaker.reloaded.protocol.payload
import dev.snapmaker.reloaded.protocol.readPayload

data class CrosslightOffset(val xMm: Double, val yMm: Double)

/** Describes supported laser settings only; never unlocks, enables or connects automatically. */
object LaserCommands {
    fun power(moduleKey: Int, percent: FixedPoint): ControllerCommand<Unit> {
        require(percent.milliunits in 0..100000)
        return fixed(2, moduleKey, percent)
    }
    fun focusAssistLight(moduleKey: Int, enabled: Boolean): ControllerCommand<Unit> = flag(3, moduleKey, enabled)
    fun focalLength(moduleKey: Int, millimeters: FixedPoint): ControllerCommand<Unit> {
        require(millimeters.milliunits in 0..65535) { "Focal length storage is uint16 thousandths" }
        return fixed(4, moduleKey, millimeters)
    }
    fun softwareLock(moduleKey: Int, locked: Boolean): ControllerCommand<Unit> = flag(7, moduleKey, locked)
    fun platformHeight(moduleKey: Int, millimeters: FixedPoint): ControllerCommand<Unit> = fixed(8, moduleKey, millimeters)
    fun rotaryCenterHeight(moduleKey: Int, millimeters: FixedPoint): ControllerCommand<Unit> = fixed(9, moduleKey, millimeters)
    fun crosslight(moduleKey: Int, enabled: Boolean): ControllerCommand<Unit> = flag(0x0b, moduleKey, enabled)
    fun crosslightOffset(moduleKey: Int, x: FixedPoint, y: FixedPoint): ControllerCommand<Unit> {
        require(x.milliunits in -50000..50000 && y.milliunits in -50000..50000)
        return command(0x12, 0x10, payload { u8(moduleKey); fixed(x); fixed(y) })
    }
    fun weakPower(moduleKey: Int, percent: FixedPoint): ControllerCommand<Unit> {
        require(percent.milliunits in 200..3000) { "A400 weak-power interval is 0.2..3.0 percent" }
        return fixed(0x14, moduleKey, percent)
    }
    fun readCrosslight(moduleKey: Int): ControllerQuery<ControllerReply<Boolean>> =
        ControllerQuery(0x12, 0x0c, payload { u8(moduleKey) }) { bytes -> readPayload(bytes) { reader ->
            val result = reader.u8()
            // Module-query failure includes 0xff; early validation errors contain result only.
            if (result == 0) ControllerReply(result, reader.bool())
            else { if (bytes.size == 2 && reader.u8() != 255) throw ProtocolException("Invalid crosslight failure sentinel"); ControllerReply(result, null) }
        } }
    fun readCrosslightOffset(moduleKey: Int): ControllerQuery<ControllerReply<CrosslightOffset>> =
        cachedQuery(0x11, moduleKey, 9) { CrosslightOffset(it.fixed(), it.fixed()) }
    fun readWeakPower(moduleKey: Int): ControllerQuery<ControllerReply<Double>> =
        cachedQuery(0x13, moduleKey, 5) { it.fixed() }

    private fun <T> cachedQuery(id: Int, key: Int, cachedBytes: Int, decode: (dev.snapmaker.reloaded.protocol.PayloadReader) -> T) =
        ControllerQuery(0x12, id, payload { u8(key) }) { bytes ->
            readPayload(bytes) { reader ->
                val result = reader.u8()
                // The handler sends cached values even when CAN retrieval fails. Do not present them as fresh success.
                val value = if (result == 0 || bytes.size == cachedBytes) decode(reader) else null
                ControllerReply(result, if (result == 0) value else null)
            }
        }

    private fun flag(id: Int, key: Int, value: Boolean) = command(0x12, id, payload { u8(key); u8(if (value) 1 else 0) })
    private fun fixed(id: Int, key: Int, value: FixedPoint) = command(0x12, id, payload { u8(key); fixed(value) })
}

/** ID 2 only. The A400 burns 21 lines, then sends a separate A8:05 request. */
fun laserFocusSweep() = ControllerCommand(0xa8, 4, payload { i32(500) }, resultCompletion(0xa8, 5))
