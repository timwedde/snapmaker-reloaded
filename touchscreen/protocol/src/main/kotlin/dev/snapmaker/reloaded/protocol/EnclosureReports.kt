package dev.snapmaker.reloaded.protocol

/** 15:a0 concatenates complete enclosure status records, with the same layout as 15:01. */
object EnclosureReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(0x15, 0xa0)
    fun decode(bytes: ByteArray): List<EnclosureStatus> =
        decodeReportRecords(bytes, { "Controller rejected enclosure report ($it)" }, "Duplicate enclosure report module", EnclosureStatus::key) { enclosureStatus() }
}
