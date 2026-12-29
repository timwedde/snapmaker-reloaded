package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.payload

enum class CncControlMode(val wireValue: Int) { POWER(0), RPM(1) }
enum class CncCalibrationMode(val wireValue: Int) { TOOL_SETTING(0), TOOL_CHANGE(1), CUSTOM_TOOL_SETTING(2), MANUAL_TOOL_SETTING(3) }

object CncCommands {
    fun power(moduleKey: Int, percent: Int): ControllerCommand<Unit> {
        require(percent in 0..100)
        return command(0x11, 2, payload { u8(moduleKey); u8(percent) })
    }
    fun rpm(moduleKey: Int, rpm: Int): ControllerCommand<Unit> {
        require(rpm in 0..65535) { "The A400 handler clamps its uint32 input to uint16" }
        return command(0x11, 3, payload { u8(moduleKey); u16(rpm); u16(0) })
    }
    fun mode(moduleKey: Int, mode: CncControlMode): ControllerCommand<Unit> = command(0x11, 4, payload { u8(moduleKey); u8(mode.wireValue) })
    fun enabled(moduleKey: Int, enabled: Boolean): ControllerCommand<Unit> = command(0x11, 5, payload { u8(moduleKey); u8(if (enabled) 1 else 0) })
    // Calibration set a4 uses mode only, unlike the keyed toolhead set11 commands.
    fun enterCalibration(mode: CncCalibrationMode): ControllerCommand<Unit> = command(0xa4, 0, payload { u8(mode.wireValue) })
    fun exitCalibration(): ControllerCommand<Unit> = command(0xa4, 1, byteArrayOf(0))
}
