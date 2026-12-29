package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.protocol.payload
import dev.snapmaker.reloaded.protocol.readPayload

enum class MotionAxis(val wireValue: Int) { X(0), Y(1), Z(2), A(3), B(4), C(5) }
enum class HomeAxis(val wireValue: Int) { ALL(0), X(1), Y(2), Z(3) }
enum class CoordinateSystem(val wireValue: Int) { MACHINE(0), WORK(1) }
data class AxisPosition(val axis: MotionAxis, val position: FixedPoint)

/** A400 service/motion_platform.cpp. Positions use logical coordinates; speeds are uint16 mm/min. */
object MotionCommands {
    fun coordinateSystem(system: CoordinateSystem): ControllerCommand<Unit> =
        command(1, 0x31, payload { u8(system.wireValue) })
    fun origin(positions: List<AxisPosition>): ControllerCommand<Unit> {
        validateAxes(positions, 6)
        return command(1, 0x32, positionsPayload(positions))
    }
    fun move(positions: List<AxisPosition>, speedMmPerMinute: Int): ControllerCommand<CoordinateInfo> {
        validateAxes(positions, 5)
        require(positions.none { it.axis == MotionAxis.C }) { "A400 move handler ignores C" }
        return ControllerCommand(1, 0x34, positionsPayload(positions) + payload { u16(speedMmPerMinute); u8(0) },
            ControllerCompletion(1, 0x33, ::decodeMoveCompletion))
    }
    fun home(axis: HomeAxis): ControllerCommand<Unit> =
        ControllerCommand(1, 0x35, payload { u8(axis.wireValue) }, resultCompletion(1, 0x36))

    private fun decodeMoveCompletion(bytes: ByteArray): ControllerReply<CoordinateInfo> = readPayload(bytes) { r ->
        val result = r.u8()
        if (result != 0) ControllerReply(result, null)
        else {
            val homed = !r.bool(); val system = r.u8(); val aligned = r.bool()
            fun axes(): List<AxisValue> = List(r.u8()) { AxisValue(r.u8(), r.fixed()) }
            ControllerReply(result, CoordinateInfo(homed, system, aligned, axes(), axes()))
        }
    }
    private fun validateAxes(positions: List<AxisPosition>, max: Int) {
        require(positions.size in 1..max)
        require(positions.map { it.axis }.distinct().size == positions.size) { "Duplicate axis" }
    }
    private fun positionsPayload(positions: List<AxisPosition>): ByteArray = payload {
        u8(positions.size); positions.forEach { u8(it.axis.wireValue); fixed(it.position) }
    }
}
