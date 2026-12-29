package dev.snapmaker.reloaded.protocol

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
