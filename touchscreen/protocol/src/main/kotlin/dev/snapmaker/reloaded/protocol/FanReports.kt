package dev.snapmaker.reloaded.protocol

data class FdmFanReport(val key: Int, val fans: List<FanInfo>)

/** Native FDM fan telemetry uses 10:a3. */
object FanReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(0x10, 0xa3)
    fun decode(bytes: ByteArray): List<FdmFanReport> =
        decodeReportRecords(bytes, { "Controller rejected fan report ($it)" }, "Duplicate fan report module", FdmFanReport::key) {
            FdmFanReport(u8(), array { fanInfo() })
        }
}
