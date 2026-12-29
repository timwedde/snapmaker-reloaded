package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.payload

enum class BedHeatMode(val wireValue: Int) { CENTER(0), GLOBAL(1) }

/** A400 module/bed_virt.cpp hmi_set_bed_* handlers; temperatures are signed int16 whole °C. */
object BedCommands {
    /** Whole copies the center target to outer (both capped at 80); Center clears outer. */
    fun heatMode(moduleKey: Int, mode: BedHeatMode): ControllerCommand<Unit> =
        command(0x14, 3, payload { u8(moduleKey); u8(mode.wireValue) })

    /** Null mode writes 0xff, which explicitly retains the current heat mode. */
    fun temperatureWithMode(moduleKey: Int, celsius: Int, mode: BedHeatMode?): ControllerCommand<Unit> {
        require(celsius in 0..Short.MAX_VALUE)
        return command(0x14, 4, payload { u8(moduleKey); u8(mode?.wireValue ?: 255); i16(celsius) })
    }
}
