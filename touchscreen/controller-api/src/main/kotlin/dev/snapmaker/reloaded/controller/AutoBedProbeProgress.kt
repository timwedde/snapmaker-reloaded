package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ProtocolException
import java.util.BitSet

/** Coverage of one automatic probing run. Full coverage is not exit/save completion. */
class AutoBedProbeProgress(val grid: Int) {
    private val calibrationGrid = BedCalibrationGrid(grid)
    val totalPoints = calibrationGrid.totalPoints
    private val observed = BitSet(totalPoints)
    val reportedPointIds: Set<Int> get() = (1..totalPoints).filterTo(linkedSetOf()) { observed.get(it - 1) }
    val reportedPoints: Int get() = observed.cardinality()
    val allPointsReported: Boolean get() = reportedPoints == totalPoints

    /** Duplicate coordinates retain their location without increasing coverage. */
    fun observe(report: BedProbeProgress): BedProbeLocation {
        if (report.result != 0) throw ProtocolException("Bed probe report failed (${report.result})")
        if (report.point !in 1..totalPoints || report.reserved != 0)
            throw ProtocolException("Invalid automatic bed probe report")
        val index = report.point - 1
        observed.set(index)
        return calibrationGrid.location(report.point)
    }
}
