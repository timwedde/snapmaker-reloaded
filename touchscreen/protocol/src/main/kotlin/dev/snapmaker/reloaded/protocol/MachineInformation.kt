package dev.snapmaker.reloaded.protocol

data class LinearStatus(val key: Int, val homed: Boolean, val endstop: Boolean, val endstopEnabled: Boolean, val lead: Double)
data class LaserStatus(val key: Int, val status: Int, val focalLengthWord: Int, val platformHeight: Double,
    val rotaryHeight: Double, val currentPower: Double, val targetPower: Double, val fans: List<FanInfo>)
data class LaserSafetyStatus(val key: Int, val state: Int, val temperature: Double, val pitch: Double, val roll: Double)

/** Audited against A400 linear_virt.cpp and toolhead_laser.cpp; none changes machine settings. */
object MachineInformationCommands {
    fun linearStatus(key: Int): ReadOnlyRequest<LinearStatus> =
        ReadOnlyRequest(0x13, 1, moduleKeyPayload(key)) { r ->
            LinearStatus(r.u8(), r.bool(), r.bool(), r.bool(), r.fixed()).also {
                if (it.key != key) throw ProtocolException("Linear response module key mismatch")
            }
        }
    fun laserStatus(key: Int): ReadOnlyRequest<LaserStatus> =
        ReadOnlyRequest(0x12, 1, moduleKeyPayload(key)) { r ->
            LaserStatus(r.u8(), r.u8(), r.u32().toInt(), r.fixed(), r.fixed(), r.fixed(), r.fixed(), r.array { r.fanInfo() }).also {
                if (it.key != key) throw ProtocolException("Laser response module key mismatch")
            }
        }
    /** Registered only by 20W/40W heads; no echoed module key. */
    fun fireSensitivity(key: Int): ReadOnlyRequest<Int> =
        ReadOnlyRequest(0x12, 14, moduleKeyPayload(key)) { it.u16() }
}

object LaserSafetyReports {
    fun matches(frame: SacpFrame) = frame.isControllerReport(0x12, 0xa0)
    fun decode(bytes: ByteArray): List<LaserSafetyStatus> =
        decodeReportRecords(bytes, { "Controller rejected laser safety report" }, "Duplicate laser safety module", LaserSafetyStatus::key) {
            LaserSafetyStatus(u8(), u8(), fixed(), fixed(), fixed())
        }
}
