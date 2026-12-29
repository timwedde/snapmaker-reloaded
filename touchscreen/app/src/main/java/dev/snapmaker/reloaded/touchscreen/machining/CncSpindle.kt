package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.controller.AccessoryWorkType
import dev.snapmaker.reloaded.controller.CncCommands
import dev.snapmaker.reloaded.controller.CncControlMode
import dev.snapmaker.reloaded.protocol.CncStatus
import dev.snapmaker.reloaded.protocol.EnclosureStatus

/** A400CNCControlFragment and S30CNCControlViewModel select the unit by head type. */
internal enum class CncSpindle(val mode: CncControlMode, val settings: IntProgression) {
    STANDARD(CncControlMode.POWER, 0..100 step 5),
    HIGH_POWER(CncControlMode.RPM, 8000..18000 step 500);

    fun target(status: CncStatus): Long =
        if (this == HIGH_POWER) status.targetRpm else status.targetPower.toLong()

    fun setTarget(key: Int, value: Int) = when {
        !accepts(value) -> error("Invalid CNC target")
        this == HIGH_POWER -> CncCommands.rpm(key, value)
        else -> CncCommands.power(key, value)
    }

    fun accepts(value: Int) = value in settings.first..settings.last && value % settings.step == 0

    fun canStart(key: Int, value: Int, status: CncStatus, enclosure: EnclosureStatus?) =
        value > 0 && accepts(value) && status.key == key && status.stopped() &&
            status.controlMode == mode.wireValue && target(status) == value.toLong() &&
            enclosure?.status == 2 && !enclosure.doorOpen &&
            enclosure.doorChecks.singleOrNull { it.workType == AccessoryWorkType.CNC.wireValue }?.enabled == true

    companion object {
        fun forDevice(id: Int) = when (id) {
            1 -> STANDARD
            15 -> HIGH_POWER
            else -> error("Unknown CNC module")
        }
    }
}

// A400 hmi_get_cnc_info hardcodes head_active=false. State 2 is still stopping.
internal fun CncStatus.stopped() = status == 2 && runState == 0 && currentPower == 0 && currentRpm == 0L
