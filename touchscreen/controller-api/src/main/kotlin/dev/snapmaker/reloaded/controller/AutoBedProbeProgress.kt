package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ProtocolException

/** Coverage of one automatic probing run. Full coverage is not exit/save completion. */
class AutoBedProbeProgress(val grid: Int) {
    private val calibrationGrid = BedCalibrationGrid.forSize(grid)
    val totalPoints = calibrationGrid.totalPoints
    private var lowMask = 0L
    private var highMask = 0L
    private var cachedReportedPointIds: Set<Int>? = emptySet()
    val reportedPointIds: Set<Int>
        get() = cachedReportedPointIds ?: BitMaskPointSet(lowMask, highMask).also { cachedReportedPointIds = it }
    val reportedPoints: Int get() = java.lang.Long.bitCount(lowMask) + java.lang.Long.bitCount(highMask)
    val allPointsReported: Boolean get() = reportedPoints == totalPoints

    /** Duplicate coordinates retain their location without increasing coverage. */
    fun observe(report: BedProbeProgress): BedProbeLocation {
        if (report.result != 0) throw ProtocolException("Bed probe report failed (${report.result})")
        if (report.point !in 1..totalPoints || report.reserved != 0)
            throw ProtocolException("Invalid automatic bed probe report")
        val index = report.point - 1
        if (index < 64) {
            val bit = 1L shl index
            if ((lowMask and bit) == 0L) {
                lowMask = lowMask or bit
                cachedReportedPointIds = null
            }
        } else {
            val bit = 1L shl (index - 64)
            if ((highMask and bit) == 0L) {
                highMask = highMask or bit
                cachedReportedPointIds = null
            }
        }
        return calibrationGrid.location(report.point)
    }

    private class BitMaskPointSet(private val low: Long, private val high: Long) : AbstractSet<Int>() {
        override val size: Int = java.lang.Long.bitCount(low) + java.lang.Long.bitCount(high)

        override fun isEmpty(): Boolean = low == 0L && high == 0L

        override fun contains(element: Int): Boolean {
            val index = element - 1
            return when {
                index in 0..63 -> (low and (1L shl index)) != 0L
                index in 64..127 -> (high and (1L shl (index - 64))) != 0L
                else -> false
            }
        }

        override fun iterator(): Iterator<Int> = object : Iterator<Int> {
            private var remLow = low
            private var remHigh = high

            override fun hasNext(): Boolean = remLow != 0L || remHigh != 0L

            override fun next(): Int {
                if (remLow != 0L) {
                    val bit = java.lang.Long.numberOfTrailingZeros(remLow)
                    remLow = remLow and (remLow - 1L)
                    return bit + 1
                }
                if (remHigh != 0L) {
                    val bit = java.lang.Long.numberOfTrailingZeros(remHigh)
                    remHigh = remHigh and (remHigh - 1L)
                    return bit + 65
                }
                throw NoSuchElementException()
            }
        }

        override fun equals(other: Any?): Boolean =
            if (other is BitMaskPointSet) low == other.low && high == other.high else super.equals(other)
    }
}
