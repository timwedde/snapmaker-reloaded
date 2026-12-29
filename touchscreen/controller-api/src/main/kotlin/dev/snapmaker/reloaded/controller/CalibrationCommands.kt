package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ProtocolException
import dev.snapmaker.reloaded.protocol.payload
import dev.snapmaker.reloaded.protocol.readPayload

/** Values are A400 bed_level.h modes, not the broader stock app's cross-SKU mode list. */
enum class CalibrationMode(val wireValue: Int) {
    AUTO_BED(2), MANUAL_BED(3), AUTO_BED_DETECTION(52), MANUAL_BED_DETECTION(53), PROBE_SENSOR(54), XY(101),
}
enum class ProbeSensorStep(val wireValue: Int) { PROBE_LEFT(0), PROBE_RIGHT(1), MANUAL_RIGHT(2), CAPTURE_RIGHT_AND_SWITCH_LEFT(3) }
data class ExtruderZOffset(val extruder: Int, val millimeters: Double)
/** point is a one-based row-major coordinate ID, not the number of completed probes. */
data class BedProbeProgress(val result: Int, val point: Int, val reserved: Int)

/** Calibration payloads. Entry changes controller mode and motion settings; point/exit operations move axes. */
object CalibrationCommands {
    fun enter(mode: CalibrationMode): ControllerCommand<Unit> = command(0xa0, 0, payload { u8(mode.wireValue) })
    /** Acceptance only; progress does not establish exit or persistence completion. */
    fun startBed(grid: Int): ControllerCommand<Unit> {
        require(grid in 2..11) { "A400 grid dimension must be 2..11" }
        return command(0xa0, 3, payload { u8(grid) })
    }
    /** Manual point ID is one-based row-major. Completion follows capture of the previous point and motion. */
    fun probePoint(grid: Int, index: Int): ControllerCommand<Unit> {
        require(grid in 2..11) { "A400 grid dimension must be 2..11" }
        require(index in 1..grid * grid) { "A400 point must be 1..${grid * grid} for the selected grid" }
        return ControllerCommand(0xa0, 4, payload { u8(index) }, resultCompletion(0xa0, 0x0b))
    }
    fun exit(save: Boolean): ControllerCommand<Unit> =
        ControllerCommand(0xa0, 6, payload { u8(if (save) 1 else 0) }, resultCompletion(0xa0, 0x0c))
    fun abortAutoBed(): ControllerCommand<Unit> =
        ControllerCommand(0xa0, 9, byteArrayOf(), resultCompletion(0xa0, 0x0e))
    fun detectBedPosition(extruder: Extruder): ControllerCommand<Unit> =
        ControllerCommand(0xa0, 0x12, payload { u8(extruder.wireValue) }, resultCompletion(0xa0, 0x17))
    fun probeSensor(step: ProbeSensorStep): ControllerCommand<Unit> =
        ControllerCommand(0xa0, 0x13, payload { u8(step.wireValue) }, resultCompletion(0xa0, 0x18))
    fun liveZOffset(moduleKey: Int, extruder: Extruder, offset: FixedPoint): ControllerCommand<Unit> {
        require(offset.milliunits in -500..500) { "A400 LIVE_Z_OFFSET_LIMIT is ±0.5 mm" }
        return ControllerCommand(0xa0, 0x15, payload { u8(moduleKey); u8(extruder.wireValue); fixed(offset) }, resultCompletion(0xa0, 0x19))
    }
    fun liveZOffsets(moduleKey: Int): ControllerQuery<ControllerReply<List<ExtruderZOffset>>> =
        ControllerQuery(0xa0, 0x16, payload { u8(moduleKey) }) { bytes -> readPayload(bytes) { reader ->
            val result = reader.u8()
            if (result != 0) ControllerReply(result, null)
            else {
                if (reader.u8() != moduleKey) throw ProtocolException("Z-offset response module mismatch")
                val offsets = List(reader.u8()) { ExtruderZOffset(reader.u8(), reader.fixed()) }
                if (offsets.map { it.extruder }.distinct().size != offsets.size) throw ProtocolException("Duplicate extruder offset")
                ControllerReply(result, offsets)
            }
        } }
    // start_auto_bed_leveling sends ACK-attribute a0:a1 frames with these three bytes.
    fun decodeBedProbeProgress(bytes: ByteArray): BedProbeProgress = readPayload(bytes) { BedProbeProgress(it.u8(), it.u8(), it.u8()) }
}
