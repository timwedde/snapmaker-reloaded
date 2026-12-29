package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.payload

/** Accessory enums deliberately differ from job work type: LASER=1, CNC=2 here. */
enum class AccessoryWorkType(val wireValue: Int) { FDM(0), LASER(1), CNC(2) }
enum class PurifierGear(val wireValue: Int) { OFF(0), LOW(1), MEDIUM(2), HIGH(3) }

object EnclosureCommands {
    fun light(moduleKey: Int, percent: Int): ControllerCommand<Unit> = level(2, moduleKey, percent)
    fun fan(moduleKey: Int, percent: Int): ControllerCommand<Unit> = level(4, moduleKey, percent)
    /** Setter updates the RAM mask and dispatches M500; ACK is not EEPROM completion proof. */
    fun doorDetection(moduleKey: Int, workType: AccessoryWorkType, enabled: Boolean): ControllerCommand<Unit> {
        require(enabled || workType != AccessoryWorkType.LASER) { "Laser door detection must stay enabled" }
        return command(0x15, 3, payload { u8(moduleKey); u8(workType.wireValue); u8(if (enabled) 1 else 0) })
    }
    private fun level(id: Int, key: Int, percent: Int): ControllerCommand<Unit> {
        require(percent in 0..100)
        return command(0x15, id, payload { u8(key); u8(percent) })
    }
}

object PurifierCommands {
    fun gear(moduleKey: Int, gear: PurifierGear): ControllerCommand<Unit> = command(0x17, 2, payload { u8(moduleKey); u8(gear.wireValue) })
    fun enabled(moduleKey: Int, enabled: Boolean): ControllerCommand<Unit> = command(0x17, 3, payload { u8(moduleKey); u8(if (enabled) 1 else 0) })
    /** Updates the per-work-type setting, not the current blower state. */
    fun automaticStart(moduleKey: Int, workType: AccessoryWorkType, enabled: Boolean): ControllerCommand<Unit> =
        command(0x17, 4, payload { u8(moduleKey); u8(workType.wireValue); u8(if (enabled) 1 else 0) })
    fun readAutomaticStart(moduleKey: Int, workType: AccessoryWorkType): ControllerQuery<ControllerReply<Boolean>> =
        controllerQuery(0x17, 5, payload { u8(moduleKey); u8(workType.wireValue) }) { it.bool() }
    /** Seconds; 65535 means leave running after a job. ACK is not M500 completion proof. */
    fun automaticStopDelay(moduleKey: Int, workType: AccessoryWorkType, seconds: Int): ControllerCommand<Unit> =
        command(0x17, 6, payload { u8(moduleKey); u8(workType.wireValue); u16(seconds) })
    fun readAutomaticStopDelay(moduleKey: Int, workType: AccessoryWorkType): ControllerQuery<ControllerReply<Int>> =
        controllerQuery(0x17, 7, payload { u8(moduleKey); u8(workType.wireValue) }) { it.u16() }
}
