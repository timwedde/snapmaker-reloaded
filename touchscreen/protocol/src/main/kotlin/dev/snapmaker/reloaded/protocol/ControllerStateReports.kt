package dev.snapmaker.reloaded.protocol

/** Supplied A400 SystemStatus values; unrecognized wire bytes remain unrecognized. */
enum class ControllerMode(val code: Int) {
    IDLE(0), STARTING(1), PRINTING(2), PAUSING(3), PAUSED(4), STOPPING(5), STOPPED(6),
    FINISHING(7), COMPLETED(8), RECOVERING(9), RESUMING(10), EMERGENCY_STOP(11), POWER_LOSS(12), REPLACING_PARTS(13),
    XY_CALIBRATION(31), XY_CALIBRATION_PRINTING(32), AUTO_BED_LEVELING(33), MANUAL_BED_LEVELING(34),
    AUTO_BED_DETECTION(35), MANUAL_BED_DETECTION(36), PROBE_CALIBRATION(37),
    THICKNESS_DETECTION(63), PLATFORM_DETECTION(64), CAMERA_CAPTURE(65), FOCAL_LENGTH_DETECTION(66),
    ROTARY_CENTER_DETECTION(67), LASER_CALIBRATION_PRINTING(68), CNC_CALIBRATION(95), APP_UPGRADE(127), FIRMWARE_UPGRADE(128);

    companion object {
        private val byCode = arrayOfNulls<ControllerMode>(129).apply {
            for (mode in entries) this[mode.code] = mode
        }
        fun fromCode(code: Int): ControllerMode? = if (code in byCode.indices) byCode[code] else null
    }
}

data class ControllerStateReport(val rawState: Int, val motionQueued: Boolean) {
    val mode: ControllerMode? get() = ControllerMode.fromCode(rawState)
}

/** Subscription-only 01:a0; there is no corresponding read-only request handler. */
object ControllerStateReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(1, 0xa0)
    fun decode(bytes: ByteArray): ControllerStateReport = readPayload(bytes) { reader ->
        val result = reader.u8()
        if (result != 0) throw ProtocolException("Controller state report failed ($result)")
        ControllerStateReport(reader.u8(), reader.bool())
    }
}
