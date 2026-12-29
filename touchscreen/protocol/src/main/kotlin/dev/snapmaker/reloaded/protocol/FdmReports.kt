package dev.snapmaker.reloaded.protocol

data class FdmExtruderReport(val key: Int, val extruders: List<ExtruderInfo>)

/** 10:a0 reports carry the actual shared runout-enable state, unlike the stale 10:01 query field. */
object FdmReports {
    fun matches(frame: SacpFrame): Boolean = frame.isControllerReport(0x10, 0xa0)
    fun decode(bytes: ByteArray): List<FdmExtruderReport> =
        decodeReportRecords(bytes, { "Controller rejected FDM report ($it)" }, "Duplicate FDM report module", FdmExtruderReport::key) {
            FdmExtruderReport(u8(), array { extruderInfo() })
        }
}
