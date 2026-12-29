package dev.snapmaker.reloaded.protocol

/** A400 double-zone bed callback records, including the final work-mode byte. */
object BedReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(0x14, 0xa0)
    fun decode(bytes: ByteArray): List<BedStatus> =
        decodeReportRecords(bytes, { "Controller rejected bed report ($it)" }, "Duplicate bed report module", BedStatus::key) { bedStatus() }
}

/** 15:a0 concatenates complete enclosure status records, with the same layout as 15:01. */
object EnclosureReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(0x15, 0xa0)
    fun decode(bytes: ByteArray): List<EnclosureStatus> =
        decodeReportRecords(bytes, { "Controller rejected enclosure report ($it)" }, "Duplicate enclosure report module", EnclosureStatus::key) { enclosureStatus() }
}

data class FdmFanReport(val key: Int, val fans: List<FanInfo>)

/** Native FDM fan telemetry uses 10:a3. */
object FanReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(0x10, 0xa3)
    fun decode(bytes: ByteArray): List<FdmFanReport> =
        decodeReportRecords(bytes, { "Controller rejected fan report ($it)" }, "Duplicate fan report module", FdmFanReport::key) {
            FdmFanReport(u8(), array { fanInfo() })
        }
}

data class FdmExtruderReport(val key: Int, val extruders: List<ExtruderInfo>)

/** 10:a0 reports carry the actual shared runout-enable state, unlike the stale 10:01 query field. */
object FdmReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(0x10, 0xa0)
    fun decode(bytes: ByteArray): List<FdmExtruderReport> =
        decodeReportRecords(bytes, { "Controller rejected FDM report ($it)" }, "Duplicate FDM report module", FdmExtruderReport::key) {
            FdmExtruderReport(u8(), array { extruderInfo() })
        }
}

/** Raw module feedback: temperatures are signed whole °C, durations are unsigned seconds. */
data class DryerReadings(
    val heating: Int,
    val chamberTemperature: Int,
    val targetTemperature: Int,
    val heaterTemperature: Int,
    val humidity: Int,
    val targetHumidity: Int,
    val remainingSeconds: Long,
    val targetSeconds: Long,
    val accumulatedSeconds: Long,
    val cover: Int,
    val heaterPower: Int,
)

data class DryerStatus(val key: Int, val status: Int, val readings: DryerReadings)

internal fun PayloadReader.dryerReadings() = DryerReadings(
    u8(), i16(), i16(), i16(), u16(), u16(), u32(), u32(), u32(), u8(), u8(),
)

/** Native 18:A0 concatenates result + readings, with no module key or record count.
 * Callers must establish a unique dryer inventory before associating a record with a module.
 */
object DryerReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(0x18, 0xa0)
    fun decode(bytes: ByteArray): List<DryerReadings> =
        decodeReportRecords(bytes, { "Controller rejected dryer report ($it)" }) { dryerReadings() }
}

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
