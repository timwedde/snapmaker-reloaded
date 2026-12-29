package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.payload

enum class DryerTemperature(val celsius: Int) { LOW(25), MEDIUM(50), HIGH(75) }

/** Acceptance only. Targets change in native RAM before CAN send; heating requires module feedback. */
object DryerCommands {
    fun temperature(moduleKey: Int, temperature: DryerTemperature): ControllerCommand<Unit> =
        // Native ORs the two bytes without shifting. Stock presets have a zero high byte.
        command(0x18, 2, payload { u8(moduleKey); i16(temperature.celsius) })

    fun duration(moduleKey: Int, seconds: Int): ControllerCommand<Unit> {
        require(seconds in 1800..86400 && seconds % 1800 == 0) { "Dryer duration must be 0.5–24 hours in half-hour steps" }
        return command(0x18, 3, payload { u8(moduleKey); u32(seconds.toLong()) })
    }

    fun heating(moduleKey: Int, enabled: Boolean): ControllerCommand<Unit> =
        command(0x18, 4, payload { u8(moduleKey); u8(if (enabled) 1 else 0) })
}
