package dev.snapmaker.reloaded.protocol

/** A400 double-zone bed callback records, including the final work-mode byte. */
object BedReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(0x14, 0xa0)
    fun decode(bytes: ByteArray): List<BedStatus> =
        decodeReportRecords(bytes, { "Controller rejected bed report ($it)" }, "Duplicate bed report module", BedStatus::key) { bedStatus() }
}
